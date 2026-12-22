package ch.furchert.homelab.device.integration;

import ch.furchert.homelab.device.AbstractIntegrationTest;
import ch.furchert.homelab.device.service.MqttClientService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.TestSocketUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * The Prometheus scrape over real sockets (#68): {@code /actuator/prometheus} answers on
 * {@code app.metrics.port} only, and nothing else does there.
 *
 * <p>{@link MqttClientService} is mocked, so this context adds no live subscriber to the shared
 * Mosquitto container (see {@link WebSocketAuthDisabledIntegrationTest}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMetrics
@TestPropertySource(properties = {
        "management.endpoints.web.exposure.include=health,info,prometheus",
        // What Spring Boot selects by itself on Kubernetes: X-Forwarded-* is evaluated.
        "server.forward-headers-strategy=native"
})
class MetricsPortIntegrationTest extends AbstractIntegrationTest {

    /**
     * The header Prometheus 3.1.0 sends for the {@code scrapeProtocols} of the ServiceMonitor
     * (doemefu/homelab, playbook 41). Its default list is rejected with 406 or, through
     * {@code GlobalExceptionHandler}, 500 (doemefu/homelab#418).
     */
    private static final String SCRAPE_ACCEPT =
            "application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.6,"
                    + "application/openmetrics-text;version=0.0.1;escaping=allow-utf-8;q=0.5,"
                    + "text/plain;version=0.0.4;escaping=allow-utf-8;q=0.4,*/*;q=0.3";

    private static final int METRICS_PORT = TestSocketUtils.findAvailableTcpPort();

    @DynamicPropertySource
    static void metricsPort(DynamicPropertyRegistry registry) {
        registry.add("app.metrics.port", () -> METRICS_PORT);
    }

    @MockitoBean
    MqttClientService mqttClientService;

    @LocalServerPort
    int applicationPort;

    @Test
    void metricsPort_servesTheScrapeWithoutToken() throws Exception {
        when(mqttClientService.isConnected()).thenReturn(true);

        HttpResponse<String> response = get(METRICS_PORT, "/actuator/prometheus", "Accept", SCRAPE_ACCEPT);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow())
                .startsWith("application/openmetrics-text");
        assertThat(response.body())
                .contains("jvm_memory_used_bytes{")
                .contains("device_mqtt_connected 1.0")
                .contains("device_influx_write_failures_total 0.0");
    }

    @Test
    void metricsPort_servesNothingElse() throws Exception {
        for (String path : new String[] {"/actuator/health", "/actuator", "/devices", "/swagger-ui.html", "/ws/info"}) {
            assertThat(get(METRICS_PORT, path).statusCode()).as(path).isEqualTo(403);
        }
    }

    @Test
    void applicationPort_servesHealthButNoMetrics() throws Exception {
        assertThat(get(applicationPort, "/actuator/health").statusCode()).isEqualTo(200);
        assertThat(get(applicationPort, "/actuator/prometheus").statusCode()).isEqualTo(401);
        // The port must come from the socket, not from headers.
        assertThat(get(applicationPort, "/actuator/prometheus",
                "X-Forwarded-Proto", "http", "X-Forwarded-Port", String.valueOf(METRICS_PORT)).statusCode())
                .isEqualTo(401);
    }

    private static HttpResponse<String> get(int port, String path, String... headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
