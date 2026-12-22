package ch.furchert.homelab.device.config;

import ch.furchert.homelab.device.service.MqttClientService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Prometheus metrics (#68): a second port for the scrape, and the custom meters.
 *
 * <p>{@code server.port} is routed by the Cloudflare Tunnel, so {@code /actuator/prometheus} is
 * served without a token on {@code app.metrics.port} only, which the tunnel does not route;
 * {@link SecurityConfig} denies the path everywhere else. Not {@code management.server.port}: that
 * starts a second web context and moves every actuator endpoint. A health group with an
 * {@code additional-path} could keep {@code /actuator/health} on {@code server.port} for furchert-ch
 * and the probes, but {@code /actuator/info} would leave it.
 */
@Configuration
public class MetricsConfig {

    /** Adds the metrics port to the embedded Tomcat, with a small thread pool: Prometheus is the only client. */
    @Bean
    @ConditionalOnProperty("app.metrics.port")
    static WebServerFactoryCustomizer<TomcatServletWebServerFactory> metricsConnectorCustomizer(
            @Value("${app.metrics.port}") int metricsPort) {
        return factory -> {
            Connector connector = new Connector();
            connector.setPort(metricsPort);
            connector.setProperty("minSpareThreads", "1");
            connector.setProperty("maxThreads", "4");
            factory.addAdditionalConnectors(connector);
        };
    }

    /**
     * Chain 0: everything that arrives on the metrics port. Only the scrape is served there. The
     * match uses the port of the socket ({@code getLocalPort()}); {@code getServerPort()} follows
     * the {@code Host} and {@code X-Forwarded-*} headers and must not be used here.
     */
    @Bean
    @Order(0)
    @ConditionalOnProperty("app.metrics.port")
    SecurityFilterChain metricsSecurityFilterChain(
            HttpSecurity http, @Value("${app.metrics.port}") int metricsPort) throws Exception {
        http
            .securityMatcher(request -> request.getLocalPort() == metricsPort)
            .sessionManagement(session -> session
                .sessionCreationPolicy(SessionCreationPolicy.STATELESS)
            )
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
                .anyRequest().denyAll()
            );
        return http.build();
    }

    @Bean
    MeterBinder mqttConnectionGauge(MqttClientService mqttClientService) {
        return registry -> Gauge
                .builder("device.mqtt.connected", mqttClientService, mqtt -> mqtt.isConnected() ? 1 : 0)
                .description("1 while the MQTT client is connected to the broker, else 0")
                .register(registry);
    }
}
