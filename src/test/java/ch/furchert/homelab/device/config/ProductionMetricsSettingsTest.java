package ch.furchert.homelab.device.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The test {@code application.yaml} shadows the production one on the test classpath, so this test
 * pins the metrics settings of the production file (#68). The ports are also in
 * {@code k8s/deployment.yaml}.
 */
class ProductionMetricsSettingsTest {

    @Test
    void productionConfig_servesMetricsOnTheirOwnPort() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("main", new FileSystemResource("src/main/resources/application.yaml"));

        assertThat(sources).hasSize(1);
        PropertySource<?> main = sources.getFirst();
        assertThat(main.getProperty("server.port")).isEqualTo(8081);
        assertThat(main.getProperty("app.metrics.port")).isEqualTo(8084);
        assertThat(main.getProperty("management.endpoints.web.exposure.include"))
                .isEqualTo("health,info,prometheus");
    }
}
