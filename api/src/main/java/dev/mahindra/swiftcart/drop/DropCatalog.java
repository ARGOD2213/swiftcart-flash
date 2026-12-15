package dev.mahindra.swiftcart.drop;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import dev.mahindra.swiftcart.api.ApiException;

/**
 * Hot-path lookups of drops (checkout, queue polling) without a database round trip per request.
 * Safe because an armed drop is frozen: prices, limits and times can't change once stock is loaded.
 */
@Component
public class DropCatalog {

    private static final Duration TTL = Duration.ofSeconds(5);

    private final DropRepository drops;
    private final Clock clock;
    private final Map<String, Cached> bySlug = new ConcurrentHashMap<>();
    private final Map<UUID, Cached> byId = new ConcurrentHashMap<>();

    public DropCatalog(DropRepository drops, Clock clock) {
        this.drops = drops;
        this.clock = clock;
    }

    /** A drop shoppers can act on (armed or settled). Drafts are invisible: 404, not 403. */
    public Drop visibleBySlug(String slug) {
        Instant now = clock.instant();
        Cached cached = bySlug.get(slug);
        if (cached == null || cached.expires.isBefore(now)) {
            // cache miss or older than 5 seconds: read from Postgres. "Not found" is cached too, so a flood of
            // requests for a wrong slug doesn't hit the database every time.
            Optional<Drop> found = drops.findBySlug(slug);
            cached = new Cached(found.orElse(null), now.plus(TTL));
            bySlug.put(slug, cached);
            if (found.isPresent()) {
                byId.put(found.get().id(), new Cached(found.get(), now.plus(TTL)));
            }
        }
        if (cached.drop == null || "DRAFT".equals(cached.drop.status())) {
            throw ApiException.notFound("drop_not_found", "No drop called " + slug);
        }
        return cached.drop;
    }

    public Drop byId(UUID id) {
        Instant now = clock.instant();
        Cached cached = byId.get(id);
        if (cached == null || cached.drop == null || cached.expires.isBefore(now)) {
            Drop drop = drops.findById(id).orElseThrow(() -> ApiException.notFound("drop_not_found", "No such drop"));
            cached = new Cached(drop, now.plus(TTL));
            byId.put(id, cached);
        }
        return cached.drop;
    }

    public void evict(Drop drop) {
        bySlug.remove(drop.slug());
        byId.remove(drop.id());
    }

    private record Cached(Drop drop, Instant expires) {
    }
}
