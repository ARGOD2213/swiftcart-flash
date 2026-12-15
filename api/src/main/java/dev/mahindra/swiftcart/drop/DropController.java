package dev.mahindra.swiftcart.drop;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.mahindra.swiftcart.api.ApiException;
import dev.mahindra.swiftcart.inventory.InventoryService;

/** Public, cacheable drop pages: the CDN absorbs catalogue traffic, the origin serves checkout. */
@RestController
@RequestMapping("/api/drops")
class DropController {

    private final DropRepository repository;
    private final DropCatalog catalog;
    private final InventoryService inventory;
    private final Clock clock;

    DropController(DropRepository repository, DropCatalog catalog, InventoryService inventory, Clock clock) {
        this.repository = repository;
        this.catalog = catalog;
        this.inventory = inventory;
        this.clock = clock;
    }

    @GetMapping
    ResponseEntity<List<DropView>> list() {
        Instant now = clock.instant();
        List<DropView> views = new ArrayList<>();
        for (Drop drop : repository.findVisible()) {
            views.add(DropView.of(drop, now));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofSeconds(30)).cachePublic()).body(views);
    }

    @GetMapping("/{slug}")
    ResponseEntity<DropView> get(@PathVariable String slug) {
        Drop drop = catalog.visibleBySlug(slug);
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofSeconds(30)).cachePublic())
                .body(DropView.of(drop, clock.instant()));
    }

    /** Live stock. Cached for one second at the edge: a million refreshes become one origin hit per second. */
    @GetMapping("/{slug}/stock")
    ResponseEntity<StockView> stock(@PathVariable String slug) {
        Drop drop = catalog.visibleBySlug(slug);
        Instant now = clock.instant();
        StockView view;
        try {
            InventoryService.Stock stock = inventory.stock(drop.id());
            String state = drop.phase(now).name();
            if (stock.soldOut() && drop.phase(now) != Drop.Phase.ENDED) {
                state = "SOLD_OUT";
            }
            view = new StockView(state, stock.available(), stock.pendingReservations(), now);
        } catch (ApiException e) {
            // Redis is down: stock is a nice-to-have on the page; the drop page still renders with "unknown"
            view = new StockView(drop.phase(now).name(), Map.of(), 0, now);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofSeconds(1)).cachePublic()).body(view);
    }

    record DropView(String slug, String name, String description, String imageUrl, Instant queueOpensAt,
            Instant opensAt, Instant closesAt, int perCustomerLimit, int reservationTtlSeconds, String phase,
            List<SkuView> skus) {

        static DropView of(Drop drop, Instant now) {
            List<SkuView> skus = new ArrayList<>();
            for (Drop.Sku sku : drop.skus()) {
                skus.add(new SkuView(sku.code(), sku.name(), sku.priceMinor(), sku.currency(), sku.initialStock()));
            }
            return new DropView(drop.slug(), drop.name(), drop.description(), drop.imageUrl(), drop.queueOpensAt(),
                    drop.opensAt(), drop.closesAt(), drop.perCustomerLimit(), drop.reservationTtlSeconds(),
                    drop.phase(now).name(), skus);
        }
    }

    record SkuView(String code, String name, long priceMinor, String currency, int totalUnits) {
    }

    record StockView(String state, Map<String, Long> available, long heldInCheckout, Instant asOf) {
    }
}
