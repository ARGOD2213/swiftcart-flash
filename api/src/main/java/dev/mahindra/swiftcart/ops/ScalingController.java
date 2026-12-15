package dev.mahindra.swiftcart.ops;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.mahindra.swiftcart.config.SwiftcartProperties;
import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.drop.DropRepository;

/**
 * Drop-aware pre-scaling. KEDA's metrics-api scaler polls this and scales checkout pods to
 * {@code checkoutReplicas} from {@code lead} before a drop opens until it closes, sized from the drop's expected
 * peak. Pods are warm before the crowd arrives instead of scaling after the spike hits; CPU-based scaling still
 * applies on top. Internal only: the ingress doesn't route {@code /internal}.
 */
@RestController
class ScalingController {

    private final DropRepository drops;
    private final SwiftcartProperties.Scaling scaling;
    private final Clock clock;

    ScalingController(DropRepository drops, SwiftcartProperties props, Clock clock) {
        this.drops = drops;
        this.scaling = props.scaling();
        this.clock = clock;
    }

    @GetMapping("/internal/scaling")
    Map<String, Object> scaling() {
        Instant now = clock.instant();
        // the busiest drop that is about to open (within the lead time) or is live right now
        Drop busiest = null;
        for (Drop drop : drops.findActive(now)) {
            boolean warmUpStarted = !now.isBefore(drop.opensAt().minus(scaling.lead()));
            boolean stillOpen = now.isBefore(drop.closesAt());
            if (warmUpStarted && stillOpen) {
                if (busiest == null || drop.expectedPeakRps() > busiest.expectedPeakRps()) {
                    busiest = drop;
                }
            }
        }
        if (busiest == null) {
            return Map.of("checkoutReplicas", scaling.minReplicas(), "reason", "no drop soon");
        }
        int rpsPerPod = Math.max(1, scaling.rpsPerPod());
        int needed = (int) Math.ceil((double) busiest.expectedPeakRps() / rpsPerPod);
        int replicas = Math.max(scaling.minReplicas(), Math.min(scaling.maxReplicas(), needed));
        return Map.of(
                "checkoutReplicas", replicas,
                "reason", "drop " + busiest.slug() + " expects " + busiest.expectedPeakRps() + " rps");
    }
}
