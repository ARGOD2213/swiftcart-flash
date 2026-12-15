package dev.mahindra.swiftcart.checkout;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.mahindra.swiftcart.api.ApiException;
import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.inventory.InventoryService;
import dev.mahindra.swiftcart.inventory.InventoryService.ReserveResult;
import dev.mahindra.swiftcart.order.Order;
import dev.mahindra.swiftcart.order.OrderRepository;
import dev.mahindra.swiftcart.order.OrderView;
import dev.mahindra.swiftcart.order.PaymentSessions;
import dev.mahindra.swiftcart.payment.Gateways;
import dev.mahindra.swiftcart.payment.PaymentGateway;

/**
 * One checkout: reserve units atomically in Redis, write the order, open a payment with the gateway.
 *
 * <p>The reservation id is derived from (customer, idempotency key), so a retry after a crash finds the same
 * reservation instead of taking a second one. If the order write fails, the units are released at once; if the
 * process dies before that, the reservation simply expires.
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    private final InventoryService inventory;
    private final OrderRepository orders;
    private final PaymentSessions sessions;
    private final Gateways gateways;
    private final ObjectMapper json;

    public CheckoutService(InventoryService inventory, OrderRepository orders, PaymentSessions sessions, Gateways gateways,
            ObjectMapper json) {
        this.inventory = inventory;
        this.orders = orders;
        this.sessions = sessions;
        this.gateways = gateways;
        this.json = json;
    }

    public OrderView checkout(Drop drop, UUID customer, String idempotencyKey, CheckoutRequest request) {
        // Step 1: validate the request against the drop (cheap checks, no Redis or DB yet)
        Drop.Sku sku = findSku(drop, request.sku());
        checkQuantityWithinLimit(drop, request.quantity());
        String phone = normalizePhone(request.phone());
        long amountMinor = totalAmount(sku, request.quantity());

        // Step 2: take the units in Redis. One Lua script does "check stock + check limits + decrement" atomically.
        UUID reservationId = reservationId(customer, idempotencyKey);
        ReserveResult reservation = inventory.reserve(drop.id(), sku.code(), request.quantity(), customer, phone, reservationId);
        refuseUnlessHeld(reservation, drop);

        // Step 3: write the order row (PENDING_PAYMENT). If this fails, give the units back.
        Order newOrder = pendingOrder(drop, sku, customer, idempotencyKey, request, phone, amountMinor, reservationId,
                reservation.expiresAt());
        Order order = saveOrderOrReleaseUnits(newOrder, drop, sku);

        // Step 4: open the payment with the gateway. If the gateway is down the order is still reserved and the
        // shopper can retry with POST /api/orders/{id}/payment-session.
        Optional<PaymentGateway.Session> session = sessions.ensure(order, drop);
        if (session.isPresent()) {
            return OrderView.of(order, drop, session.get(), null, List.of());
        }
        return OrderView.of(order, drop, null, "payment_unavailable", List.of());
    }

    private static Drop.Sku findSku(Drop drop, String skuCode) {
        Optional<Drop.Sku> sku = drop.sku(skuCode);
        if (sku.isEmpty()) {
            throw ApiException.badRequest("unknown_sku", "This drop has no SKU " + skuCode);
        }
        return sku.get();
    }

    private static void checkQuantityWithinLimit(Drop drop, int quantity) {
        if (quantity > drop.perCustomerLimit()) {
            throw ApiException.badRequest("quantity_over_limit", "At most " + drop.perCustomerLimit() + " per customer")
                    .with("limit", drop.perCustomerLimit());
        }
    }

    private static String normalizePhone(String rawPhone) {
        Optional<String> phone = Phones.normalizeIndianMobile(rawPhone);
        if (phone.isEmpty()) {
            throw ApiException.badRequest("invalid_phone", "Enter a 10-digit Indian mobile number");
        }
        return phone.get();
    }

    /** Price comes from the SKU on the server, never from the client. multiplyExact refuses to overflow. */
    private static long totalAmount(Drop.Sku sku, int quantity) {
        try {
            return Math.multiplyExact(sku.priceMinor(), (long) quantity);
        } catch (ArithmeticException e) {
            throw ApiException.badRequest("amount_too_large", "That order is too large");
        }
    }

    private Order pendingOrder(Drop drop, Drop.Sku sku, UUID customer, String idempotencyKey, CheckoutRequest request,
            String phone, long amountMinor, UUID reservationId, Instant reservedUntil) {
        String gatewayName = gateways.active().name();
        return new Order(
                UUID.randomUUID(),            // id
                drop.id(),                    // dropId
                sku.id(),                     // skuId
                customer,                     // customerId
                request.quantity(),           // quantity
                sku.priceMinor(),             // unitPriceMinor
                amountMinor,                  // amountMinor
                sku.currency(),               // currency
                phone,                        // phone
                addressJson(request.address()), // shippingAddressJson
                Order.Status.PENDING_PAYMENT, // status
                reservationId,                // reservationId
                reservedUntil,                // reservedUntil
                idempotencyKey,               // idempotencyKey
                gatewayName,                  // gateway
                null, null, null, null, null, null, null, null, null); // filled in later (payment, fulfilment)
    }

    /**
     * Inserts the order. orders.reservation_id is UNIQUE, so a retried checkout gets the existing row back instead of
     * a second order. If the insert fails, the units are released now rather than waiting for the hold to expire.
     */
    private Order saveOrderOrReleaseUnits(Order newOrder, Drop drop, Drop.Sku sku) {
        try {
            return orders.insertOrGet(newOrder);
        } catch (RuntimeException e) {
            log.error("Order write failed after reserving {} (reservation {}); releasing", sku.code(),
                    newOrder.reservationId(), e);
            try {
                inventory.release(drop.id(), newOrder.reservationId(), false);
            } catch (RuntimeException releaseFailed) {
                // Redis is also unhappy: the hold has a TTL, so the reaper gives the units back when it expires
                log.warn("Release failed too; the reservation will expire on its own", releaseFailed);
            }
            throw ApiException.unavailable("order_unavailable", "We couldn't save your order; please try again");
        }
    }

    /** Deterministic per (customer, key): a retried request maps to the same reservation. */
    static UUID reservationId(UUID customer, String idempotencyKey) {
        return UUID.nameUUIDFromBytes((customer + ":" + idempotencyKey).getBytes(StandardCharsets.UTF_8));
    }

    /** Turns the Lua script's answer into an HTTP error, unless the units are held (OK, or DUPLICATE for a retry). */
    private static void refuseUnlessHeld(ReserveResult result, Drop drop) {
        switch (result.code()) {
            case OK, DUPLICATE -> {
            }
            case NOT_READY -> throw ApiException.unavailable("inventory_unavailable", "The drop is getting ready; retry in a moment");
            case NOT_OPEN -> throw ApiException.conflict("drop_not_open", "This drop hasn't opened yet").with("opensAt", drop.opensAt());
            case CLOSED -> throw ApiException.conflict("drop_closed", "This drop has ended");
            case SOLD_OUT -> throw ApiException.conflict("sold_out", "Sold out");
            case INSUFFICIENT -> throw ApiException.conflict("insufficient_stock", "Only " + result.value() + " left")
                    .with("available", result.value());
            case LIMIT -> throw ApiException.conflict("limit_reached",
                    "You can buy " + drop.perCustomerLimit() + " per drop; you can add " + result.value() + " more")
                    .with("limit", drop.perCustomerLimit()).with("remainingAllowance", result.value());
            case PHONE_LIMIT -> throw ApiException.conflict("phone_limit_reached",
                    "This phone number has reached the limit for this drop").with("remainingAllowance", result.value());
            case UNKNOWN_SKU -> throw ApiException.badRequest("unknown_sku", "This drop has no such SKU");
            case BAD_QTY -> throw ApiException.badRequest("quantity_over_limit", "At most " + result.value() + " per customer")
                    .with("limit", result.value());
            default -> throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "unexpected", "Unexpected inventory answer");
        }
    }

    private String addressJson(CheckoutRequest.Address address) {
        try {
            return json.writeValueAsString(address);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
