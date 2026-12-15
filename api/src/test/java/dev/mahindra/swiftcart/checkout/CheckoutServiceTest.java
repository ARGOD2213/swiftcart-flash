package dev.mahindra.swiftcart.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.mahindra.swiftcart.api.ApiException;
import dev.mahindra.swiftcart.drop.Drop;
import dev.mahindra.swiftcart.inventory.InventoryService;
import dev.mahindra.swiftcart.inventory.InventoryService.ReserveResult;
import dev.mahindra.swiftcart.inventory.InventoryService.ReserveResult.Code;
import dev.mahindra.swiftcart.order.Order;
import dev.mahindra.swiftcart.order.OrderRepository;
import dev.mahindra.swiftcart.order.OrderView;
import dev.mahindra.swiftcart.order.PaymentSessions;
import dev.mahindra.swiftcart.payment.Gateways;
import dev.mahindra.swiftcart.payment.PaymentGateway;

/**
 * The checkout orchestration without Redis or Postgres: what is checked before any unit is taken, how every
 * inventory answer maps to an HTTP error, and that units are never stranded when the order write fails.
 */
class CheckoutServiceTest {

    private static final UUID DROP_ID = UUID.randomUUID();
    private static final Drop.Sku SKU = new Drop.Sku(UUID.randomUUID(), DROP_ID, "SNK-9", "Size 9", 1_299_900, "INR", 50);
    private static final Drop DROP = new Drop(DROP_ID, "midnight-runner", "Midnight Runner", "", null,
            Instant.now().minusSeconds(600), Instant.now().minusSeconds(60), Instant.now().plusSeconds(3600), 2, 50, 600,
            1000, "ARMED", List.of(SKU));
    private static final CheckoutRequest.Address ADDRESS =
            new CheckoutRequest.Address("Asha Rao", "12 MG Road", null, "Bengaluru", "Karnataka", "560001");

    private InventoryService inventory;
    private OrderRepository orders;
    private PaymentSessions sessions;
    private CheckoutService service;
    private final UUID customer = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        inventory = mock(InventoryService.class);
        orders = mock(OrderRepository.class);
        sessions = mock(PaymentSessions.class);
        Gateways gateways = mock(Gateways.class);
        PaymentGateway gateway = mock(PaymentGateway.class);
        when(gateway.name()).thenReturn("simulator");
        when(gateways.active()).thenReturn(gateway);
        when(sessions.ensure(any(), any())).thenReturn(Optional.empty());
        service = new CheckoutService(inventory, orders, sessions, gateways, new ObjectMapper());
    }

    @Test
    void theReservationIdIsTheSameForARetryAndDifferentForAnyOtherRequest() {
        UUID other = UUID.randomUUID();
        assertThat(CheckoutService.reservationId(customer, "key-1")).isEqualTo(CheckoutService.reservationId(customer, "key-1"));
        assertThat(CheckoutService.reservationId(customer, "key-1")).isNotEqualTo(CheckoutService.reservationId(customer, "key-2"));
        // two shoppers who happen to pick the same key still get separate holds
        assertThat(CheckoutService.reservationId(customer, "key-1")).isNotEqualTo(CheckoutService.reservationId(other, "key-1"));
    }

    @Test
    void aSuccessfulCheckoutReservesWithTheDerivedIdAndPricesOnTheServer() {
        reserveAnswers(new ReserveResult(Code.OK, 48, Instant.now().plusSeconds(600)));
        when(orders.insertOrGet(any())).thenAnswer(inv -> inv.getArgument(0));

        OrderView view = service.checkout(DROP, customer, "key-1", request(2, "98765 43210"));

        UUID expected = CheckoutService.reservationId(customer, "key-1");
        verify(inventory).reserve(DROP_ID, "SNK-9", 2, customer, "+919876543210", expected);
        ArgumentCaptor<Order> written = ArgumentCaptor.forClass(Order.class);
        verify(orders).insertOrGet(written.capture());
        assertThat(written.getValue().reservationId()).isEqualTo(expected);
        assertThat(written.getValue().amountMinor()).isEqualTo(2 * 1_299_900L);
        assertThat(written.getValue().status()).isEqualTo(Order.Status.PENDING_PAYMENT);
        assertThat(view.status()).isEqualTo("PENDING_PAYMENT");
        verify(inventory, never()).release(any(), any(), eq(false));
    }

    @Test
    void aRetriedRequestThatFindsItsHoldReturnsTheExistingOrder() {
        reserveAnswers(new ReserveResult(Code.DUPLICATE, 0, Instant.now().plusSeconds(300)));
        when(orders.insertOrGet(any())).thenAnswer(inv -> inv.getArgument(0));

        OrderView view = service.checkout(DROP, customer, "key-1", request(1, "9876543210"));

        assertThat(view.status()).isEqualTo("PENDING_PAYMENT");
        verify(inventory, never()).release(any(), any(), eq(false));
    }

    @Test
    void whenTheOrderWriteFailsTheUnitsAreReleasedAtOnce() {
        reserveAnswers(new ReserveResult(Code.OK, 49, Instant.now().plusSeconds(600)));
        when(orders.insertOrGet(any())).thenThrow(new DataAccessResourceFailureException("database down"));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service.checkout(DROP, customer, "key-1", request(1, "9876543210")));

        assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(e.code()).isEqualTo("order_unavailable");
        assertThat(e.retryAfterSeconds()).isPositive();
        verify(inventory).release(DROP_ID, CheckoutService.reservationId(customer, "key-1"), false);
        verifyNoInteractions(sessions); // no payment is opened for an order that doesn't exist
    }

    @Test
    void ifTheReleaseFailsTooTheShopperStillGetsARetryableAnswer() {
        reserveAnswers(new ReserveResult(Code.OK, 49, Instant.now().plusSeconds(600)));
        when(orders.insertOrGet(any())).thenThrow(new DataAccessResourceFailureException("database down"));
        when(inventory.release(any(), any(), eq(false)))
                .thenThrow(ApiException.unavailable("inventory_unavailable", "redis down"));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service.checkout(DROP, customer, "key-1", request(1, "9876543210")));

        // the hold is left to expire on its own; the shopper is told to retry, not shown the Redis error
        assertThat(e.code()).isEqualTo("order_unavailable");
    }

    @ParameterizedTest(name = "{0} -> {1} {2}")
    @CsvSource({
            "SOLD_OUT,     409, sold_out",
            "INSUFFICIENT, 409, insufficient_stock",
            "LIMIT,        409, limit_reached",
            "PHONE_LIMIT,  409, phone_limit_reached",
            "NOT_OPEN,     409, drop_not_open",
            "CLOSED,       409, drop_closed",
            "NOT_READY,    503, inventory_unavailable",
            "UNKNOWN_SKU,  400, unknown_sku",
            "BAD_QTY,      400, quantity_over_limit"
    })
    void everyRefusalFromInventoryBecomesAClearErrorAndWritesNoOrder(Code code, int status, String errorCode) {
        reserveAnswers(new ReserveResult(code, 1, null));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service.checkout(DROP, customer, "key-1", request(1, "9876543210")));

        assertThat(e.status().value()).isEqualTo(status);
        assertThat(e.code()).isEqualTo(errorCode);
        verifyNoInteractions(orders, sessions);
    }

    @Test
    void aQuantityOverTheLimitIsRefusedBeforeAnyUnitIsTaken() {
        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service.checkout(DROP, customer, "key-1", request(3, "9876543210")));

        assertThat(e.code()).isEqualTo("quantity_over_limit");
        assertThat(e.extras()).containsEntry("limit", 2);
        verifyNoInteractions(inventory, orders);
    }

    @Test
    void anInvalidPhoneOrUnknownSkuIsRefusedBeforeAnyUnitIsTaken() {
        assertThat(catchThrowableOfType(ApiException.class,
                () -> service.checkout(DROP, customer, "key-1", request(1, "12345"))).code()).isEqualTo("invalid_phone");
        assertThat(catchThrowableOfType(ApiException.class,
                () -> service.checkout(DROP, customer, "key-1",
                        new CheckoutRequest("NOPE", 1, "9876543210", ADDRESS))).code()).isEqualTo("unknown_sku");
        verifyNoInteractions(inventory, orders);
    }

    @Test
    void anAmountThatWouldOverflowIsRefusedInsteadOfWrappingAround() {
        Drop.Sku pricey = new Drop.Sku(UUID.randomUUID(), DROP_ID, "GOLD", "Gold", Long.MAX_VALUE / 2 + 1, "INR", 1);
        Drop drop = new Drop(DROP_ID, "gold", "Gold", "", null, DROP.queueOpensAt(), DROP.opensAt(), DROP.closesAt(), 2,
                50, 600, 1000, "ARMED", List.of(pricey));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service.checkout(drop, customer, "key-1", new CheckoutRequest("GOLD", 2, "9876543210", ADDRESS)));

        assertThat(e.code()).isEqualTo("amount_too_large");
        verifyNoInteractions(inventory, orders);
    }

    private void reserveAnswers(ReserveResult result) {
        when(inventory.reserve(any(), anyString(), anyInt(), any(), anyString(), any())).thenReturn(result);
    }

    private static CheckoutRequest request(int quantity, String phone) {
        return new CheckoutRequest("SNK-9", quantity, phone, ADDRESS);
    }
}
