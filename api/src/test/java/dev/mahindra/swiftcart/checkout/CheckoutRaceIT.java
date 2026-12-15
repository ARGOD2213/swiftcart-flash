package dev.mahindra.swiftcart.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

import com.fasterxml.jackson.databind.JsonNode;

import dev.mahindra.swiftcart.IntegrationTest;
import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.ops.AuditService;

/**
 * The whole checkout path (HTTP, Redis, Postgres, payment webhook) under a crowd: Redis and the order log must
 * agree that exactly the stock was sold, and every winner's retry and duplicate webhook must change nothing.
 */
class CheckoutRaceIT extends IntegrationTest {

    @Autowired
    AuditService audit;

    private record Attempt(Shopper shopper, String key, String body, MvcResult result) {
    }

    @Test
    void aCrowdBuyingThroughTheApiSellsExactlyTheStockAndTheOrderLogAgrees() throws Exception {
        int units = 20;
        int shoppers = 60;
        Drop d = liveDrop(units, 2);

        ExecutorService pool = Executors.newFixedThreadPool(24);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Attempt>> futures = new ArrayList<>();
        for (int i = 0; i < shoppers; i++) {
            Shopper s = shopper();
            String key = UUID.randomUUID().toString();
            String body = body("TEE-M", 1, "+91" + phone(5000 + i));
            futures.add(pool.submit(() -> {
                go.await();
                return new Attempt(s, key, body, checkout(s, d, key, body));
            }));
        }
        go.countDown();
        List<Attempt> attempts = new ArrayList<>();
        for (Future<Attempt> f : futures) {
            attempts.add(f.get(60, TimeUnit.SECONDS));
        }
        pool.shutdown();

        List<Attempt> winners = attempts.stream().filter(a -> a.result().getResponse().getStatus() == 201).toList();
        List<Attempt> losers = attempts.stream().filter(a -> a.result().getResponse().getStatus() != 201).toList();
        assertThat(winners).hasSize(units);
        assertThat(losers).hasSize(shoppers - units).allSatisfy(a -> {
            assertThat(a.result().getResponse().getStatus()).isEqualTo(409);
            assertThat(json.readTree(a.result().getResponse().getContentAsString()).path("code").asText()).isEqualTo("sold_out");
        });
        assertThat(stock(d, "TEE-M")).isZero();
        assertThat(stock(d, "TEE-L")).isEqualTo(units);
        assertThat(jdbc.sql("select coalesce(sum(quantity), 0) from orders where drop_id = ?").param(d.id())
                .query(Long.class).single()).isEqualTo(units);

        // every winner pays; the gateway delivers each webhook twice
        for (Attempt w : winners) {
            JsonNode order = json.readTree(w.result().getResponse().getContentAsString());
            pay(order);
            pay(order);
        }
        assertThat(jdbc.sql("select count(*) from orders where drop_id = ? and status = 'PAID'").param(d.id())
                .query(Long.class).single()).isEqualTo(units);

        // a winner retrying the same checkout gets the same order back, and takes nothing more
        Attempt w = winners.get(0);
        MvcResult retry = checkout(w.shopper(), d, w.key(), w.body());
        assertThat(retry.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
        assertThat(json.readTree(retry.getResponse().getContentAsString()).path("id").asText())
                .isEqualTo(json.readTree(w.result().getResponse().getContentAsString()).path("id").asText());
        assertThat(stock(d, "TEE-M")).isZero();

        AuditService.Report report = audit.audit(d);
        assertThat(report.ok()).as(report.toString()).isTrue();
        assertThat(report.ordersChargedMoreThanOnce()).isZero();
        assertThat(report.skus()).filteredOn(l -> l.sku().equals("TEE-M"))
                .singleElement().satisfies(l -> {
                    assertThat(l.paidUnits()).isEqualTo(units);
                    assertThat(l.redisAvailable()).isZero();
                    assertThat(l.oversold()).isFalse();
                });
    }
}
