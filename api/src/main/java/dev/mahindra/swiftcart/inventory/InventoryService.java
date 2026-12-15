package dev.mahindra.swiftcart.inventory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import dev.mahindra.swiftcart.api.ApiException;
import dev.mahindra.swiftcart.drop.Drop;

/**
 * Stock during a drop lives in Redis and changes only through Lua scripts, which Redis runs one at a time:
 * the check ("is there stock? is the customer under the limit?") and the decrement can't be interleaved with
 * another buyer's, so the counter can't go below zero.
 *
 * <p>If Redis is unreachable or not ready, callers get {@code 503 inventory_unavailable}. The service never
 * guesses stock from anywhere else while selling, because a guess is how oversells happen.
 */
@Component
public class InventoryService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(InventoryService.class);

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE = RedisScript.of(new ClassPathResource("scripts/reserve.lua"), List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RELEASE = RedisScript.of(new ClassPathResource("scripts/release.lua"), List.class);
    private static final RedisScript<String> CONFIRM = RedisScript.of(new ClassPathResource("scripts/confirm.lua"), String.class);
    private static final RedisScript<String> ARM = RedisScript.of(new ClassPathResource("scripts/arm.lua"), String.class);

    /** Keys live until a week after the drop closes, so audits and late payments still find them. */
    static final long KEEP_AFTER_CLOSE_MS = 7L * 24 * 3600 * 1000;

    private final StringRedisTemplate redis;

    public InventoryService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Loads stock. Returns false if the drop was already armed (its live stock is left untouched). */
    public boolean arm(Drop drop) {
        List<String> args = new ArrayList<>();
        args.add(String.valueOf(drop.opensAt().toEpochMilli()));
        args.add(String.valueOf(drop.closesAt().toEpochMilli()));
        args.add(String.valueOf(drop.perCustomerLimit()));
        args.add(String.valueOf(drop.reservationTtl().toMillis()));
        args.add(String.valueOf(expireAt(drop)));
        for (Drop.Sku sku : drop.skus()) {
            args.add(sku.code());
            args.add(String.valueOf(sku.initialStock()));
        }
        List<String> keys = List.of(Keys.meta(drop.id()), Keys.stock(drop.id()));
        String result = callRedis(() -> redis.execute(ARM, keys, args.toArray()));
        return "ARMED".equals(result);
    }

    /**
     * Runs reserve.lua. Redis executes a Lua script as one command, so no other buyer's script can run between
     * "is there stock?" and "take it": that is what makes overselling impossible without any lock.
     */
    @SuppressWarnings("unchecked")
    public ReserveResult reserve(UUID drop, String sku, int quantity, UUID customer, String phone, UUID reservation) {
        List<String> keys = List.of(Keys.meta(drop), Keys.stock(drop), Keys.heldByCustomer(drop), Keys.heldByPhone(drop),
                Keys.reservation(drop, reservation), Keys.expiry(drop));
        List<Object> reply = callRedis(() -> redis.execute(RESERVE, keys,
                sku, String.valueOf(quantity), customer.toString(), phone, reservation.toString()));
        ReserveResult.Code code = ReserveResult.Code.valueOf(String.valueOf(reply.get(0)));
        long value = toLong(reply.get(1));
        long expiresAtMillis = toLong(reply.get(2));
        Instant expiresAt = null;
        if (expiresAtMillis > 0) {
            expiresAt = Instant.ofEpochMilli(expiresAtMillis);
        }
        return new ReserveResult(code, value, expiresAt);
    }

    /** {@code onlyIfExpired}: the reaper's mode; a cancel releases a held reservation immediately. */
    @SuppressWarnings("unchecked")
    public ReleaseResult release(UUID drop, UUID reservation, boolean onlyIfExpired) {
        List<String> keys = List.of(Keys.meta(drop), Keys.stock(drop), Keys.heldByCustomer(drop), Keys.heldByPhone(drop),
                Keys.reservation(drop, reservation), Keys.expiry(drop));
        // "expire" = only if the hold time is really up (reaper); "cancel" = release now (shopper cancelled)
        String releaseMode = onlyIfExpired ? "expire" : "cancel";
        List<Object> reply = callRedis(() -> redis.execute(RELEASE, keys, reservation.toString(), releaseMode));
        return ReleaseResult.valueOf(String.valueOf(reply.get(0)));
    }

    public ConfirmResult confirm(UUID drop, UUID reservation) {
        List<String> keys = List.of(Keys.meta(drop), Keys.reservation(drop, reservation), Keys.expiry(drop));
        String reply = callRedis(() -> redis.execute(CONFIRM, keys, reservation.toString()));
        return ConfirmResult.valueOf(reply);
    }

    /** Units left per SKU code, in SKU order of the map Redis returns. Empty if the drop isn't loaded. */
    public Map<String, Long> available(UUID drop) {
        Map<Object, Object> raw = callRedis(() -> redis.opsForHash().entries(Keys.stock(drop)));
        Map<String, Long> unitsBySku = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> entry : raw.entrySet()) {
            unitsBySku.put(String.valueOf(entry.getKey()), Long.parseLong(String.valueOf(entry.getValue())));
        }
        return unitsBySku;
    }

    /** Held-but-unpaid reservations. While any exist, sold-out units may still come back. */
    public long pendingReservations(UUID drop) {
        Long count = callRedis(() -> redis.opsForZSet().zCard(Keys.expiry(drop)));
        if (count == null) {
            return 0;
        }
        return count;
    }

    public String state(UUID drop) {
        Object state = callRedis(() -> redis.opsForHash().get(Keys.meta(drop), "state"));
        if (state == null) {
            return "MISSING";
        }
        return String.valueOf(state);
    }

    /** Reservation ids whose hold time is up, oldest first. */
    public List<UUID> due(UUID drop, Instant now, int max) {
        // the expiry sorted set is scored by "hold ends at" millis, so this is "everything that ended before now"
        Set<String> ids = callRedis(() -> redis.opsForZSet().rangeByScore(Keys.expiry(drop), 0, now.toEpochMilli(), 0, max));
        List<UUID> due = new ArrayList<>();
        if (ids == null) {
            return due;
        }
        for (String id : ids) {
            due.add(UUID.fromString(id));
        }
        return due;
    }

    public Stock stock(UUID drop) {
        Map<String, Long> available = available(drop);
        long pending = pendingReservations(drop);
        long totalLeft = 0;
        for (long units : available.values()) {
            totalLeft += units;
        }
        // sold out only if nothing is left AND nothing is held (a held unit may come back when its hold expires)
        boolean soldOut = totalLeft <= 0 && pending == 0 && !available.isEmpty();
        return new Stock(available, pending, soldOut);
    }

    static long expireAt(Drop drop) {
        return drop.closesAt().toEpochMilli() + KEEP_AFTER_CLOSE_MS;
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }

    /** Every Redis call goes through here: a connection problem becomes a clean 503, never a guess. */
    private static <T> T callRedis(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException e) {
            log.warn("Redis call failed: {}", e.getMessage());
            throw ApiException.unavailable("inventory_unavailable", "Inventory is briefly unavailable; retry in a moment");
        }
    }

    public record ReserveResult(Code code, long value, Instant expiresAt) {

        public boolean held() {
            return code == Code.OK || code == Code.DUPLICATE;
        }

        public enum Code {
            OK, DUPLICATE, NOT_READY, NOT_OPEN, CLOSED, SOLD_OUT, INSUFFICIENT, LIMIT, PHONE_LIMIT, UNKNOWN_SKU, BAD_QTY
        }
    }

    public enum ReleaseResult {
        RELEASED, MISSING, CONFIRMED, NOT_EXPIRED, NOT_READY
    }

    public enum ConfirmResult {
        CONFIRMED, ALREADY, MISSING, NOT_READY
    }

    /** {@code soldOut}: nothing left and nothing held that could come back. */
    public record Stock(Map<String, Long> available, long pendingReservations, boolean soldOut) {
    }
}
