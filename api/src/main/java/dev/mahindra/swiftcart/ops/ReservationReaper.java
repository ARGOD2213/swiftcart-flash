package dev.mahindra.swiftcart.ops;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.drop.DropRepository;
import dev.mahindra.swiftcart.inventory.InventoryService;
import dev.mahindra.swiftcart.inventory.InventoryService.ReleaseResult;
import dev.mahindra.swiftcart.order.Order;
import dev.mahindra.swiftcart.order.OrderRepository;

/**
 * Gives unpaid reservations back when their hold time is up, once a second, on one pod.
 *
 * <p>Two passes: the Redis expiry set (the normal path), and a database safety net for pending orders whose hold
 * ended minutes ago, in case Redis lost the expiry entry. Releasing is idempotent and never touches a paid
 * reservation, so a payment racing the reaper either wins (units kept) or arrives after and is rescued/refunded.
 */
@Component
@ConditionalOnProperty(name = "swiftcart.jobs.enabled", havingValue = "true")
public class ReservationReaper {

    private static final Logger log = LoggerFactory.getLogger(ReservationReaper.class);
    private static final Duration SAFETY_NET_GRACE = Duration.ofMinutes(2);

    private final DropRepository drops;
    private final InventoryService inventory;
    private final OrderRepository orders;
    private final Locks locks;
    private final Clock clock;

    public ReservationReaper(DropRepository drops, InventoryService inventory, OrderRepository orders, Locks locks, Clock clock) {
        this.drops = drops;
        this.inventory = inventory;
        this.orders = orders;
        this.locks = locks;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${swiftcart.jobs.reaper-interval-ms:1000}", initialDelay = 2000)
    public void scheduled() {
        try {
            locks.asLeader("reaper", this::reap, 0);
        } catch (RuntimeException e) {
            log.warn("Reaper round failed: {}", e.getMessage());
        }
    }

    /** Returns how many reservations were released. */
    public int reap() {
        Instant now = clock.instant();
        int released = 0;
        for (Drop drop : drops.findActive(now)) {
            released += releaseExpiredHolds(drop, now);
        }
        releaseOverdueOrdersFromDatabase(now);
        if (released > 0) {
            log.info("Released {} expired reservations", released);
        }
        return released;
    }

    /** Pass 1 (normal path): read due reservation ids from the Redis expiry sorted set and release each one. */
    private int releaseExpiredHolds(Drop drop, Instant now) {
        int released = 0;
        try {
            for (UUID reservation : inventory.due(drop.id(), now, 500)) {
                // release.lua re-checks "is it still unpaid and really expired?" atomically, so a payment that
                // confirmed the reservation a moment ago is never undone here
                ReleaseResult result = inventory.release(drop.id(), reservation, true);
                if (result == ReleaseResult.RELEASED) {
                    orders.expire(reservation);
                    released++;
                } else if (result == ReleaseResult.MISSING) {
                    orders.expire(reservation);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Reaper skipped drop {}: {}", drop.slug(), e.getMessage());
        }
        return released;
    }

    /**
     * Pass 2 (safety net): PENDING_PAYMENT orders whose hold ended over two minutes ago, in case Redis lost the
     * expiry entry. orders.expire() is a conditional update (where status = 'PENDING_PAYMENT'), so it is safe to repeat.
     */
    private void releaseOverdueOrdersFromDatabase(Instant now) {
        for (Order order : orders.overdue(now.minus(SAFETY_NET_GRACE), 200)) {
            try {
                ReleaseResult result = inventory.release(order.dropId(), order.reservationId(), true);
                if (result == ReleaseResult.RELEASED || result == ReleaseResult.MISSING) {
                    orders.expire(order.reservationId());
                }
            } catch (RuntimeException e) {
                log.warn("Safety net skipped order {}: {}", order.id(), e.getMessage());
            }
        }
    }
}
