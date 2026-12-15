package dev.mahindra.swiftcart.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import dev.mahindra.swiftcart.IntegrationTest;
import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.inventory.InventoryService.ConfirmResult;
import dev.mahindra.swiftcart.inventory.InventoryService.ReleaseResult;
import dev.mahindra.swiftcart.inventory.InventoryService.ReserveResult.Code;

/**
 * Invariants of the Lua inventory when every operation runs at once, not just checkouts:
 *
 * <ul>
 * <li>stock is never observed below zero, at any moment;</li>
 * <li>units are conserved: available + held + paid always equals the initial stock;</li>
 * <li>per-customer counters match the holds that still exist;</li>
 * <li>a payment and the reaper racing for the same hold never both win.</li>
 * </ul>
 */
class InventoryConcurrencyIT extends IntegrationTest {

    private static final String SKU = "TEE-M";

    private enum Fate { CANCELLED, PAID, STILL_HELD }

    private record Hold(UUID reservation, UUID customer, int qty, Fate fate) {
    }

    @Test
    void unitsAreConservedAndStockNeverDipsBelowZeroUnderAMixedRace() throws Exception {
        int initial = 60;
        Drop d = liveDrop(initial, 2);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong lowestSeen = new AtomicLong(Long.MAX_VALUE);

        // a watcher samples the live counter while the race runs
        Thread watcher = new Thread(() -> {
            while (running.get()) {
                Object v = redis.opsForHash().get(Keys.stock(d.id()), SKU);
                lowestSeen.accumulateAndGet(Long.parseLong(String.valueOf(v)), Math::min);
            }
        });
        watcher.start();

        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Hold>> futures = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            int n = i;
            futures.add(pool.submit(() -> {
                start.await();
                Random random = new Random(n);
                UUID customer = UUID.randomUUID();
                UUID reservation = UUID.randomUUID();
                int qty = 1 + random.nextInt(2);
                var r = inventory.reserve(d.id(), SKU, qty, customer, "+91" + phone(n), reservation);
                if (r.code() != Code.OK) {
                    return null;
                }
                return switch (random.nextInt(3)) {
                    case 0 -> {
                        assertThat(inventory.release(d.id(), reservation, false)).isEqualTo(ReleaseResult.RELEASED);
                        yield new Hold(reservation, customer, qty, Fate.CANCELLED);
                    }
                    case 1 -> {
                        assertThat(inventory.confirm(d.id(), reservation)).isEqualTo(ConfirmResult.CONFIRMED);
                        yield new Hold(reservation, customer, qty, Fate.PAID);
                    }
                    default -> new Hold(reservation, customer, qty, Fate.STILL_HELD);
                };
            }));
        }
        start.countDown();
        List<Hold> holds = new ArrayList<>();
        for (Future<Hold> f : futures) {
            Hold h = f.get(60, TimeUnit.SECONDS);
            if (h != null) {
                holds.add(h);
            }
        }
        pool.shutdown();
        running.set(false);
        watcher.join();

        long kept = holds.stream().filter(h -> h.fate() != Fate.CANCELLED).mapToLong(Hold::qty).sum();
        long available = stock(d, SKU);

        assertThat(lowestSeen.get()).as("lowest stock ever observed").isGreaterThanOrEqualTo(0);
        assertThat(holds).extracting(Hold::fate).as("the race exercised every path")
                .contains(Fate.CANCELLED, Fate.PAID, Fate.STILL_HELD);
        assertThat(available + kept).as("available + held + paid").isEqualTo(initial);

        // what Redis itself records agrees with what the callers were told
        long heldInRedis = 0;
        for (Hold h : holds) {
            Map<Object, Object> stored = redis.opsForHash().entries(Keys.reservation(d.id(), h.reservation()));
            switch (h.fate()) {
                case CANCELLED -> assertThat(stored).isEmpty();
                case PAID -> assertThat(stored).containsEntry("state", "C");
                case STILL_HELD -> assertThat(stored).containsEntry("state", "R");
            }
            if (!stored.isEmpty()) {
                heldInRedis += Long.parseLong(String.valueOf(stored.get("qty")));
            }
        }
        assertThat(available + heldInRedis).isEqualTo(initial);

        // only unpaid holds wait in the expiry set (the reaper can't touch paid ones)
        assertThat(inventory.pendingReservations(d.id()))
                .isEqualTo(holds.stream().filter(h -> h.fate() == Fate.STILL_HELD).count());

        // per-customer counters count exactly the holds that still exist
        Map<String, Long> expected = new HashMap<>();
        holds.stream().filter(h -> h.fate() != Fate.CANCELLED)
                .forEach(h -> expected.merge(h.customer().toString(), (long) h.qty(), Long::sum));
        Map<String, Long> actual = new HashMap<>();
        redis.opsForHash().entries(Keys.heldByCustomer(d.id()))
                .forEach((k, v) -> actual.put(String.valueOf(k), Long.parseLong(String.valueOf(v))));
        assertThat(actual).isEqualTo(expected);
    }

    @Test
    void theSameReservationFiredFromManyThreadsAtOnceTakesUnitsOnce() throws Exception {
        Drop d = liveDrop(10, 2);
        UUID customer = UUID.randomUUID();
        UUID reservation = UUID.randomUUID();

        List<Code> codes = concurrently(25, i -> inventory.reserve(d.id(), SKU, 2, customer, "+919000000101", reservation).code());

        assertThat(codes).filteredOn(c -> c == Code.OK).hasSize(1);
        assertThat(codes).filteredOn(c -> c == Code.DUPLICATE).hasSize(24);
        assertThat(stock(d, SKU)).isEqualTo(8);
        assertThat(redis.opsForHash().get(Keys.heldByCustomer(d.id()), customer.toString())).isEqualTo("2");
    }

    @Test
    void aLatePaymentAndTheReaperRacingForTheSameExpiredHoldNeverBothWin() throws Exception {
        int initial = 40;
        Drop d = liveDrop(initial, 2);
        List<UUID> reservations = new ArrayList<>();
        for (int i = 0; i < initial; i++) {
            UUID reservation = UUID.randomUUID();
            assertThat(inventory.reserve(d.id(), SKU, 1, UUID.randomUUID(), "+91" + phone(200 + i), reservation).code())
                    .isEqualTo(Code.OK);
            expire(d, reservation);
            reservations.add(reservation);
        }
        assertThat(stock(d, SKU)).isZero();

        // for every hold, the payment's confirm and the reaper's release start at the same instant
        ExecutorService pool = Executors.newFixedThreadPool(16);
        Map<UUID, Future<ConfirmResult>> confirms = new ConcurrentHashMap<>();
        Map<UUID, Future<ReleaseResult>> releases = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        for (UUID reservation : reservations) {
            confirms.put(reservation, pool.submit(() -> {
                start.await();
                return inventory.confirm(d.id(), reservation);
            }));
            releases.put(reservation, pool.submit(() -> {
                start.await();
                return inventory.release(d.id(), reservation, true);
            }));
        }
        start.countDown();

        int paid = 0;
        int returned = 0;
        for (UUID reservation : reservations) {
            ConfirmResult confirm = confirms.get(reservation).get(30, TimeUnit.SECONDS);
            ReleaseResult release = releases.get(reservation).get(30, TimeUnit.SECONDS);
            if (confirm == ConfirmResult.CONFIRMED) {
                assertThat(release).as("reaper after payment").isEqualTo(ReleaseResult.CONFIRMED);
                paid++;
            } else {
                assertThat(confirm).as("payment after reaper").isEqualTo(ConfirmResult.MISSING);
                assertThat(release).isEqualTo(ReleaseResult.RELEASED);
                returned++;
            }
        }
        pool.shutdown();

        assertThat(paid + returned).isEqualTo(initial);
        assertThat(stock(d, SKU)).as("only the units the reaper won go back on sale").isEqualTo(returned);
        assertThat(inventory.pendingReservations(d.id())).isZero();
    }

    @Test
    void aShopperCancellingWhileTheReaperRunsGetsTheUnitsBackOnce() throws Exception {
        Drop d = liveDrop(5, 2);
        UUID customer = UUID.randomUUID();
        UUID reservation = UUID.randomUUID();
        inventory.reserve(d.id(), SKU, 2, customer, "+919000000102", reservation);
        expire(d, reservation);

        List<ReleaseResult> results = concurrently(20, i -> inventory.release(d.id(), reservation, i % 2 == 0));

        assertThat(results).filteredOn(r -> r == ReleaseResult.RELEASED).hasSize(1);
        assertThat(results).filteredOn(r -> r == ReleaseResult.MISSING).hasSize(19);
        assertThat(stock(d, SKU)).isEqualTo(5);
        assertThat(redis.opsForHash().hasKey(Keys.heldByCustomer(d.id()), customer.toString())).isFalse();
    }

    /** Moves a hold's expiry into the past without waiting for its TTL. */
    private void expire(Drop d, UUID reservation) {
        long past = System.currentTimeMillis() - 1000;
        redis.opsForHash().put(Keys.reservation(d.id(), reservation), "exp", String.valueOf(past));
        redis.opsForZSet().add(Keys.expiry(d.id()), reservation.toString(), past);
    }

    private interface Task<T> {
        T run(int i) throws Exception;
    }

    private static <T> List<T> concurrently(int n, Task<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(n, 32));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int index = i;
            futures.add(pool.submit(() -> {
                start.await();
                return task.run(index);
            }));
        }
        start.countDown();
        List<T> out = new ArrayList<>();
        for (Future<T> f : futures) {
            out.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();
        return out;
    }
}
