package dev.mahindra.swiftcart.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MvcResult;

import com.fasterxml.jackson.databind.JsonNode;

import dev.mahindra.swiftcart.IntegrationTest;
import dev.mahindra.swiftcart.api.ApiException;
import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.inventory.InventoryService;

/**
 * The idempotency key store against real Postgres, including the case the double-click tests can't reach: a pod
 * that dies in the middle of a checkout, leaving the key IN_PROGRESS and the units held in Redis.
 */
class IdempotencyIT extends IntegrationTest {

    @Autowired
    IdempotencyService idempotency;

    @Test
    void aCheckoutThatDiedMidFlightIsTakenOverAfterSixtySecondsAndTakesNoMoreUnits() throws Exception {
        Drop d = liveDrop(10, 2);
        Shopper s = shopper();
        String key = UUID.randomUUID().toString();
        String phone = uniquePhone();
        String body = body("TEE-M", 1, phone);

        // the state a pod leaves behind if it dies after reserving but before writing the order: the key is
        // IN_PROGRESS and the hold (id derived from customer + key) sits in Redis with no order row
        assertThat(idempotency.begin(s.id(), key, requestHash(d, body))).isEmpty();
        UUID reservation = CheckoutService.reservationId(s.id(), key);
        assertThat(inventory.reserve(d.id(), "TEE-M", 1, s.id(), Phones.normalizeIndianMobile(phone).orElseThrow(),
                reservation).code()).isEqualTo(InventoryService.ReserveResult.Code.OK);
        assertThat(stock(d, "TEE-M")).isEqualTo(9);

        // a retry while the first request might still be running is told to wait
        MvcResult tooSoon = checkout(s, d, key, body);
        assertThat(tooSoon.getResponse().getStatus()).isEqualTo(409);
        assertThat(tooSoon.getResponse().getHeader("Retry-After")).isEqualTo("1");
        assertThat(json.readTree(tooSoon.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("request_in_progress");

        // once the first attempt is older than the takeover window, the retry finishes the job
        jdbc.sql("update idempotency_keys set created_at = now() - interval '61 seconds' where customer_id = ? and key = ?")
                .params(s.id(), key).update();
        MvcResult retry = checkout(s, d, key, body);

        assertThat(retry.getResponse().getStatus()).isEqualTo(201);
        JsonNode order = json.readTree(retry.getResponse().getContentAsString());
        assertThat(order.path("status").asText()).isEqualTo("PENDING_PAYMENT");
        // the same hold was found, not a second one taken
        assertThat(orders.find(UUID.fromString(order.path("id").asText())).orElseThrow().reservationId())
                .isEqualTo(reservation);
        assertThat(stock(d, "TEE-M")).isEqualTo(9);
        assertThat(jdbc.sql("select count(*) from orders where customer_id = ?").param(s.id()).query(Long.class).single())
                .isEqualTo(1);

        // and from now on the key replays that order
        MvcResult replay = checkout(s, d, key, body);
        assertThat(replay.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
        assertThat(json.readTree(replay.getResponse().getContentAsString()).path("id").asText())
                .isEqualTo(order.path("id").asText());
    }

    /** The same hash the controller computes: slug plus the request as the API reads it. */
    private String requestHash(Drop d, String body) throws Exception {
        String canonical = json.writeValueAsString(json.readValue(body, CheckoutRequest.class));
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest((d.slug() + "|" + canonical).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    @Test
    void manyRequestsRacingForOneKeyHaveExactlyOneOwner() throws Exception {
        UUID customer = shopper().id();
        String key = UUID.randomUUID().toString();
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                try {
                    return idempotency.begin(customer, key, "hash-1").isEmpty() ? "owner" : "replay";
                } catch (ApiException e) {
                    return e.code();
                }
            }));
        }
        go.countDown();
        List<String> results = new ArrayList<>();
        for (Future<String> f : futures) {
            results.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(results).filteredOn("owner"::equals).hasSize(1);
        assertThat(results).filteredOn("request_in_progress"::equals).hasSize(19);
    }

    @Test
    void aCompletedKeyReplaysOnlyForTheSameRequest() {
        UUID customer = shopper().id();
        String key = UUID.randomUUID().toString();
        assertThat(idempotency.begin(customer, key, "hash-1")).isEmpty();
        idempotency.complete(customer, key, 201, "{\"id\":\"o-1\"}");

        Optional<IdempotencyService.Stored> again = idempotency.begin(customer, key, "hash-1");
        assertThat(again).hasValueSatisfying(st -> {
            assertThat(st.status()).isEqualTo(201);
            assertThat(st.body()).isEqualTo("{\"id\":\"o-1\"}");
        });
        assertThat(idempotency.completed(customer, key, "hash-1")).isPresent();
        assertThat(idempotency.completed(customer, key, "hash-2")).isEmpty();

        ApiException reused = catchThrowableOfType(ApiException.class, () -> idempotency.begin(customer, key, "hash-2"));
        assertThat(reused.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(reused.code()).isEqualTo("idempotency_key_reused");
    }

    @Test
    void keysAreScopedPerCustomerAndATransientFailureFreesTheKey() {
        UUID asha = shopper().id();
        UUID ravi = shopper().id();
        String key = UUID.randomUUID().toString();

        assertThat(idempotency.begin(asha, key, "hash-1")).isEmpty();
        // another shopper picking the same key is a different request, not a conflict
        assertThat(idempotency.begin(ravi, key, "hash-9")).isEmpty();

        // a 5xx path releases the key, so the client's retry with the same key runs again
        idempotency.release(asha, key);
        assertThat(idempotency.begin(asha, key, "hash-1")).isEmpty();
    }
}
