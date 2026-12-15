package dev.mahindra.swiftcart.inventory;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.ops.Locks;
import dev.mahindra.swiftcart.order.Order;
import dev.mahindra.swiftcart.order.OrderRepository;

/**
 * Rebuilds a drop's Redis state from the order log in Postgres: what's left per SKU, how much each customer and
 * phone holds, and every live reservation. Used when Redis lost data (failover to a replica that missed the last
 * writes, a flush, eviction) or when an operator wants to resync.
 *
 * <p>While it runs the drop is marked REBUILDING: checkouts get 503 and payment events are retried later, so
 * nothing is sold or released against half-written state. Reservations that existed only in Redis (a checkout
 * that crashed before writing its order) are dropped, which only returns units to stock.
 */
@Component
public class InventoryRebuilder {

    private static final Logger log = LoggerFactory.getLogger(InventoryRebuilder.class);

    private final StringRedisTemplate redis;
    private final OrderRepository orders;
    private final TransactionTemplate tx;
    private final Locks locks;
    private final Clock clock;

    public InventoryRebuilder(StringRedisTemplate redis, OrderRepository orders, TransactionTemplate tx, Locks locks, Clock clock) {
        this.redis = redis;
        this.orders = orders;
        this.tx = tx;
        this.locks = locks;
        this.clock = clock;
    }

    public Result rebuild(Drop drop) {
        // The work runs inside a DB transaction only so that the advisory lock below lives exactly as long as it.
        Result result = tx.execute(status -> {
            // one rebuild per drop at a time, across all pods (pg_try_advisory_xact_lock, released at commit)
            if (!locks.tryTransactionLock("rebuild:" + drop.id())) {
                log.info("Drop {} is already being rebuilt by another instance", drop.slug());
                return null;
            }
            // while REBUILDING every Lua script answers NOT_READY, so checkout returns 503 instead of selling
            redis.opsForHash().put(Keys.meta(drop.id()), "state", "REBUILDING");
            List<OrderRepository.Holding> holdings = orders.holdings(drop.id(), clock.instant());
            return rebuildFrom(drop, holdings);
        });
        if (result == null) {
            return new Result(Map.of(), 0, 0, 0);
        }
        return result;
    }

    private Result rebuildFrom(Drop drop, List<OrderRepository.Holding> holdings) {
        UUID dropId = drop.id();
        Map<UUID, String> skuCodeById = new HashMap<>();
        Map<String, Long> stock = new HashMap<>();
        for (Drop.Sku sku : drop.skus()) {
            skuCodeById.put(sku.id(), sku.code());
            stock.put(sku.code(), (long) sku.initialStock());
        }

        // stock left = initial stock - units held by orders; held per customer / phone = sum of their orders
        Map<String, Long> heldByCustomer = new HashMap<>();
        Map<String, Long> heldByPhone = new HashMap<>();
        for (OrderRepository.Holding holding : holdings) {
            String skuCode = skuCodeById.get(holding.skuId());
            stock.put(skuCode, stock.get(skuCode) - holding.quantity());
            addTo(heldByCustomer, holding.customerId().toString(), holding.quantity());
            addTo(heldByPhone, holding.phone(), holding.quantity());
        }
        long oversold = clampNegativeStockToZero(drop, stock);

        long expireAt = InventoryService.expireAt(drop);
        deleteReservations(dropId);
        redis.delete(List.of(Keys.stock(dropId), Keys.heldByCustomer(dropId), Keys.heldByPhone(dropId), Keys.expiry(dropId)));
        writeHash(Keys.stock(dropId), stock);
        writeHash(Keys.heldByCustomer(dropId), heldByCustomer);
        writeHash(Keys.heldByPhone(dropId), heldByPhone);
        int pending = writeReservations(dropId, holdings, skuCodeById, expireAt);
        for (String key : List.of(Keys.stock(dropId), Keys.heldByCustomer(dropId), Keys.heldByPhone(dropId), Keys.expiry(dropId))) {
            redis.expireAt(key, Instant.ofEpochMilli(expireAt));
        }
        markReady(drop, expireAt);

        int paid = holdings.size() - pending;
        log.info("Rebuilt inventory of drop {}: stock {}, {} live reservations, {} paid holdings", drop.slug(), stock,
                pending, paid);
        return new Result(Map.copyOf(stock), pending, paid, oversold);
    }

    /** Returns how many units the order log holds beyond the real stock (should always be 0). */
    private static long clampNegativeStockToZero(Drop drop, Map<String, Long> stock) {
        long oversold = 0;
        for (Map.Entry<String, Long> entry : stock.entrySet()) {
            if (entry.getValue() < 0) {
                oversold += -entry.getValue();
                entry.setValue(0L);
            }
        }
        if (oversold > 0) {
            log.error("Drop {}: the order log holds {} more units than exist. Stock is clamped to 0.", drop.slug(), oversold);
        }
        return oversold;
    }

    /** Recreates one reservation hash per order; unpaid ones also go back into the expiry set for the reaper. */
    private int writeReservations(UUID dropId, List<OrderRepository.Holding> holdings, Map<UUID, String> skuCodeById,
            long expireAt) {
        int pending = 0;
        for (OrderRepository.Holding holding : holdings) {
            boolean unpaid = holding.status() == Order.Status.PENDING_PAYMENT;
            String reservationState = unpaid ? "R" : "C"; // R = reserved (unpaid), C = confirmed (paid)
            String key = Keys.reservation(dropId, holding.reservationId());
            redis.opsForHash().putAll(key, Map.of(
                    "sku", skuCodeById.get(holding.skuId()),
                    "qty", String.valueOf(holding.quantity()),
                    "cust", holding.customerId().toString(),
                    "phone", holding.phone(),
                    "state", reservationState,
                    "exp", String.valueOf(holding.reservedUntil().toEpochMilli())));
            redis.expireAt(key, Instant.ofEpochMilli(expireAt));
            if (unpaid) {
                redis.opsForZSet().add(Keys.expiry(dropId), holding.reservationId().toString(),
                        holding.reservedUntil().toEpochMilli());
                pending++;
            }
        }
        return pending;
    }

    /** Writes the drop's settings back and flips the state to READY, which re-opens checkout. */
    private void markReady(Drop drop, long expireAt) {
        redis.opsForHash().putAll(Keys.meta(drop.id()), Map.of(
                "opens", String.valueOf(drop.opensAt().toEpochMilli()),
                "closes", String.valueOf(drop.closesAt().toEpochMilli()),
                "limit", String.valueOf(drop.perCustomerLimit()),
                "ttl", String.valueOf(drop.reservationTtl().toMillis()),
                "expireAt", String.valueOf(expireAt),
                "state", "READY"));
        redis.expireAt(Keys.meta(drop.id()), Instant.ofEpochMilli(expireAt));
    }

    private void writeHash(String key, Map<String, Long> values) {
        for (Map.Entry<String, Long> entry : values.entrySet()) {
            redis.opsForHash().put(key, entry.getKey(), String.valueOf(entry.getValue()));
        }
    }

    private static void addTo(Map<String, Long> totals, String key, long amount) {
        Long current = totals.get(key);
        if (current == null) {
            current = 0L;
        }
        totals.put(key, current + amount);
    }

    private void deleteReservations(UUID drop) {
        ScanOptions options = ScanOptions.scanOptions().match(Keys.reservationPattern(drop)).count(500).build();
        try (Cursor<String> cursor = redis.scan(options)) {
            Set<String> batch = new HashSet<>();
            while (cursor.hasNext()) {
                batch.add(cursor.next());
                if (batch.size() == 500) {
                    redis.delete(batch);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                redis.delete(batch);
            }
        }
    }

    public record Result(Map<String, Long> stock, int liveReservations, int paidHoldings, long oversoldUnits) {
    }
}
