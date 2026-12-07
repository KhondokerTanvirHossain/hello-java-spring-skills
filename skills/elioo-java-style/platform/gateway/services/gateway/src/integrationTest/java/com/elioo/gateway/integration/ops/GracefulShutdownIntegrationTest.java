package com.elioo.gateway.integration.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/**
 * A rollout must not cut requests in flight: the web server is stopped gracefully, within a bound the
 * deployment's termination grace covers, and it stops before the activity sender, which drains after it.
 */
class GracefulShutdownIntegrationTest extends AbstractGatewayIntegrationTest {

    @Autowired
    private Environment environment;
    @Autowired
    private ApplicationContext context;

    @Test
    void webServerStopsGracefullyAndBeforeTheActivitySenderDrains() {
        assertThat(environment.getProperty("server.shutdown")).isEqualTo("graceful");
        assertThat(environment.getProperty("spring.lifecycle.timeout-per-shutdown-phase", Duration.class))
                .isEqualTo(Duration.ofSeconds(30));

        var graceful = context.getBeansOfType(SmartLifecycle.class).values().stream()
                .filter(lifecycle -> lifecycle.getClass().getSimpleName().contains("GracefulShutdown"))
                .toList();
        assertThat(graceful).as("the web server's graceful shutdown lifecycle").isNotEmpty();
        // A higher phase stops first: the sender drains once the web server has finished with its requests.
        int sender = Integer.MAX_VALUE - 4096; // ActivitySender.getPhase(); the sender is off in this suite
        assertThat(graceful).allSatisfy(lifecycle -> assertThat(lifecycle.getPhase()).isGreaterThan(sender));
    }
}
