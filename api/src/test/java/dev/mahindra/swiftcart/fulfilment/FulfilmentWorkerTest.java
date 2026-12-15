package dev.mahindra.swiftcart.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.mahindra.swiftcart.config.SwiftcartProperties;
import software.amazon.awssdk.services.sqs.SqsClient;

/** A worker without a queue URL must refuse to start instead of polling nothing forever. */
class FulfilmentWorkerTest {

    @Test
    void workerWithoutQueueUrlFailsAtStartup() {
        assertThatThrownBy(() -> worker(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("FULFILMENT_QUEUE_URL");
        assertThatThrownBy(() -> worker(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void workerWithQueueUrlIsCreatedButNotStarted() {
        FulfilmentWorker worker = worker("https://sqs.ap-south-1.amazonaws.com/123456789012/fulfilment.fifo");
        assertThat(worker.isRunning()).isFalse();
    }

    private static FulfilmentWorker worker(String queueUrl) {
        SwiftcartProperties props = new SwiftcartProperties(
                new SwiftcartProperties.Security("jwt-secret-0123456789abcdef0123456789", "entry-secret-0123456789abcdef012345678",
                        Duration.ofHours(2), Duration.ofMinutes(10), List.of("admin@test.local"), 5, Duration.ofMinutes(15)),
                new SwiftcartProperties.Payments("simulator", null, null, new SwiftcartProperties.Simulator("sim-secret"),
                        Duration.ofMinutes(2), Duration.ofHours(24)),
                new SwiftcartProperties.Aws("ap-south-1", null, queueUrl, null),
                null,
                new SwiftcartProperties.Worker(true, 5),
                null,
                null);
        return new FulfilmentWorker(mock(SqsClient.class), mock(FulfilmentHandler.class), new ObjectMapper(), props);
    }
}
