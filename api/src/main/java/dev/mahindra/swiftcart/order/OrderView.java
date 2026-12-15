package dev.mahindra.swiftcart.order;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.payment.PaymentGateway;
import dev.mahindra.swiftcart.payment.PaymentRepository;

/** What a shopper sees of an order. {@code payment} is how to pay it while it's payable. */
public record OrderView(UUID id, String status, String drop, String sku, String skuName, int quantity,
        long unitPriceMinor, long amountMinor, String currency, Instant reservedUntil, Instant createdAt, Instant paidAt,
        String lastPaymentError, Payment payment, String paymentError, List<PaymentLine> payments) {

    public static OrderView of(Order order, Drop drop, PaymentGateway.Session session, String paymentError,
            List<PaymentRepository.StoredPayment> storedPayments) {
        String skuCode = null;
        String skuName = null;
        Optional<Drop.Sku> sku = drop.skuById(order.skuId());
        if (sku.isPresent()) {
            skuCode = sku.get().code();
            skuName = sku.get().name();
        }

        // "how to pay" is only shown while the order can still be paid
        Payment payment = null;
        if (session != null && order.status() == Order.Status.PENDING_PAYMENT) {
            payment = new Payment(session.gateway(), session.gatewayOrderId(), session.publicKey(), session.checkoutUrl(),
                    order.amountMinor(), order.currency());
        }

        List<PaymentLine> paymentLines = new ArrayList<>();
        for (PaymentRepository.StoredPayment stored : storedPayments) {
            paymentLines.add(new PaymentLine(stored.paymentId(), stored.status(), stored.amountMinor(), stored.refundReason()));
        }

        return new OrderView(order.id(), order.status().name(), drop.slug(), skuCode, skuName, order.quantity(),
                order.unitPriceMinor(), order.amountMinor(), order.currency(), order.reservedUntil(), order.createdAt(),
                order.paidAt(), order.lastPaymentError(), payment, paymentError, paymentLines);
    }

    public record Payment(String gateway, String gatewayOrderId, String keyId, String checkoutUrl, long amountMinor,
            String currency) {
    }

    public record PaymentLine(String id, String status, long amountMinor, String refundReason) {
    }
}
