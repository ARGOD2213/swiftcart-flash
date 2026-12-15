package dev.mahindra.swiftcart.startup;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import dev.mahindra.swiftcart.auth.SecurityConfig;
import dev.mahindra.swiftcart.fulfilment.FulfilmentWorker;
import dev.mahindra.swiftcart.ops.ReservationReaper;
import dev.mahindra.swiftcart.outbox.OutboxRelay;
import dev.mahindra.swiftcart.payment.Gateways;
import dev.mahindra.swiftcart.payment.RazorpayGateway;
import dev.mahindra.swiftcart.payment.StripeGateway;

/**
 * Starts the app the way Kubernetes starts it: the API pod with the default (production) profile and the worker pod
 * with the {@code worker} profile.
 *
 * <p>Why this test exists: every other context test uses the {@code dev} profile, the payment simulator and turns the
 * background job timers off. A test that swaps a bean for a stand-in also skips the code that builds the real one, so
 * a wiring problem in the real Razorpay/Stripe gateways, the scheduled jobs or the worker-only context (for example a
 * circular dependency or a bean that only exists in the web context) would pass every test and only fail on deploy.
 *
 * <p>Only outside systems are swapped: PostgreSQL and Redis run in Testcontainers, every secret is a dummy value, and
 * the payment gateways, SQS and SES point at a closed local port (9), so nothing outside this machine is called.
 */
class ProductionWiringIT {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("swiftcart").withUsername("swiftcart").withPassword("swiftcart");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static final String CLOSED_PORT = "http://localhost:9";

    static {
        POSTGRES.start();
        REDIS.start();
        // Dummy AWS credentials, so the SDK never looks for real ones (instance metadata) on this machine.
        System.setProperty("aws.accessKeyId", "dummy-access-key");
        System.setProperty("aws.secretAccessKey", "dummy-secret-key");
    }

    static void productionSettings(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("swiftcart.security.jwt-secret", () -> "dummy-jwt-secret-0123456789abcdef0123456789");
        r.add("swiftcart.security.entry-token-secret", () -> "dummy-entry-secret-0123456789abcdef01234567");
        r.add("swiftcart.security.admin-emails", () -> "admin@test.local");
        // Razorpay is the default gateway; Stripe is configured too, as when switching providers.
        r.add("swiftcart.payments.razorpay.base-url", () -> CLOSED_PORT);
        r.add("swiftcart.payments.razorpay.key-id", () -> "rzp_test_dummy");
        r.add("swiftcart.payments.razorpay.key-secret", () -> "dummy-razorpay-secret");
        r.add("swiftcart.payments.razorpay.webhook-secret", () -> "dummy-razorpay-webhook-secret");
        r.add("swiftcart.payments.stripe.base-url", () -> CLOSED_PORT);
        r.add("swiftcart.payments.stripe.secret-key", () -> "sk_test_dummy");
        r.add("swiftcart.payments.stripe.webhook-secret", () -> "whsec_dummy");
        r.add("swiftcart.aws.endpoint", () -> CLOSED_PORT);
        r.add("swiftcart.aws.fulfilment-queue-url", () -> CLOSED_PORT + "/000000000000/fulfilment.fifo");
    }

    /** API pod: default profile, real gateways, background jobs and their timers on, no worker. */
    @Nested
    @SpringBootTest
    class ApiPod {

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry r) {
            productionSettings(r);
        }

        @Autowired ApplicationContext context;
        @Autowired Gateways gateways;

        @Test
        void startsWithTheRealGatewaysAndTheBackgroundJobs() {
            assertThat(gateways.active()).isInstanceOf(RazorpayGateway.class);
            assertThat(gateways.get("stripe")).isInstanceOf(StripeGateway.class);
            assertThat(context.getBeanNamesForType(SecurityConfig.class)).hasSize(1);
            assertThat(context.getBeanNamesForType(OutboxRelay.class)).hasSize(1);
            assertThat(context.getBeanNamesForType(ReservationReaper.class)).hasSize(1);
            assertThat(context.getBeanNamesForType(FulfilmentWorker.class)).isEmpty();
        }
    }

    /** Worker pod: worker profile, no web server, no background jobs, only the fulfilment worker. */
    @Nested
    @SpringBootTest
    @ActiveProfiles("worker")
    class WorkerPod {

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry r) {
            productionSettings(r);
        }

        @Autowired ApplicationContext context;

        @Test
        void startsWithOnlyTheFulfilmentWorker() {
            assertThat(context.getBeanNamesForType(FulfilmentWorker.class)).hasSize(1);
            assertThat(context.getBeanNamesForType(SecurityConfig.class)).isEmpty();
            assertThat(context.getBeanNamesForType(OutboxRelay.class)).isEmpty();
        }
    }
}
