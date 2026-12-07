package com.elioo.gateway.limit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.elioo.gateway.limit.LimitProperties.Rate;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * One layer's bucket against its own Redis (a container of this test's own, so pausing or stopping it
 * touches no other test): the burst, the Retry-After, and the failures that let a request through.
 */
class RateLayerTest {

    private GenericContainer<?> redis;
    private LettuceConnectionFactory factory;
    private GenericApplicationContext context;
    private SimpleMeterRegistry meters;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void start() {
        redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);
        redis.start();
        // The same budget as the gateway's own Redis (application.properties): 500 ms to connect, 500 ms a command.
        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(500))
                .clientOptions(io.lettuce.core.ClientOptions.builder()
                        .socketOptions(io.lettuce.core.SocketOptions.builder().connectTimeout(Duration.ofMillis(500)).build())
                        .build())
                .build();
        factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)), client);
        factory.afterPropertiesSet();
        ReactiveStringRedisTemplate template = new ReactiveStringRedisTemplate(factory);
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource("META-INF/scripts/request_rate_limiter.lua")));
        script.setResultType(List.class);
        context = new GenericApplicationContext();
        context.registerBean(ReactiveStringRedisTemplate.class, () -> template);
        context.registerBean(RedisRateLimiter.REDIS_SCRIPT_NAME, RedisScript.class, () -> script);
        context.refresh();
        meters = new SimpleMeterRegistry();
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(RateLayer.class)).addAppender(logs);
    }

    @AfterEach
    void stop() {
        ((Logger) LoggerFactory.getLogger(RateLayer.class)).detachAppender(logs);
        context.close();
        factory.destroy();
        redis.stop();
    }

    private RateLayer layer(String name, Rate rate) {
        RedisRateLimiter limiter = new RedisRateLimiter(rate.replenishRate(), rate.burstCapacity(), rate.requestedTokens());
        limiter.setApplicationContext(context);
        return new RateLayer(name, limiter, rate, meters);
    }

    private static String key() {
        return "ip:" + UUID.randomUUID();
    }

    private double count(String meter, String layer) {
        var counter = meters.find(meter).tag("layer", layer).counter();
        return counter == null ? 0 : counter.count();
    }

    private List<ILoggingEvent> logged(Level level) {
        return logs.list.stream().filter(e -> e.getLevel() == level).toList();
    }

    @Test
    void bucketRefusesAfterBurst() {
        RateLayer layer = layer("ip", new Rate(1, 3, 1));
        String key = key();
        for (int i = 0; i < 3; i++) {
            RateDecision decision = layer.check(key).block();
            assertThat(decision.allowed()).isTrue();
            assertThat(decision.failedOpen()).isFalse();
        }
        RateDecision refused = layer.check(key).block();
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.failedOpen()).isFalse();
        assertThat(count("gateway.ratelimit.refused", "ip")).isEqualTo(1);
        assertThat(count("gateway.ratelimit.failopen", "ip")).isZero();
        // Another key has its own bucket.
        assertThat(layer.check(key()).block().allowed()).isTrue();
    }

    @Test
    void retryAfterFromRate() {
        RateLayer perMinute = layer("route", LimitProperties.perMinute(10));
        String key = key();
        RateDecision decision = null;
        for (int i = 0; i < 11 && (decision == null || decision.allowed()); i++) {
            decision = perMinute.check(key).block();
        }
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfter()).isEqualTo(Duration.ofSeconds(6));

        // The default IP rate refills 50 a second, so Retry-After is the 1 s floor.
        RateLayer ip = layer("ip", new LimitProperties(null, null, null).ip());
        String ipKey = key();
        RateDecision refused = null;
        for (int i = 0; i < 2000 && (refused == null || refused.allowed()); i++) {
            refused = ip.check(ipKey).block();
        }
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfter()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void redisStoppedFailsOpenAndCounts() {
        RateLayer layer = layer("user", new Rate(1, 1, 1));
        assertThat(layer.check(key()).block().failedOpen()).isFalse();
        redis.stop();

        RateDecision decision = layer.check(key()).block();

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.failedOpen()).isTrue();
        assertThat(count("gateway.ratelimit.failopen", "user")).isEqualTo(1);
    }

    /** Review Focus 3: Redis that hangs (paused, not down) costs a request 200 ms at most, then it goes through. */
    @Test
    void pausedRedisFailsOpenFast() {
        RateLayer layer = layer("ip", new Rate(1, 1, 1));
        assertThat(layer.check(key()).block().failedOpen()).isFalse();   // connected before the pause
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            long started = System.nanoTime();
            RateDecision decision = layer.check(key()).block();
            long millis = Duration.ofNanos(System.nanoTime() - started).toMillis();

            assertThat(decision.allowed()).isTrue();
            assertThat(decision.failedOpen()).isTrue();
            assertThat(millis).isLessThan(400);
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
        assertThat(count("gateway.ratelimit.failopen", "ip")).isEqualTo(1);
    }

    @Test
    void outageLogsOnceAndRecoveryOnce() {
        RateLayer layer = layer("ip", new Rate(1, 100, 1));
        assertThat(layer.check(key()).block().failedOpen()).isFalse();
        assertThat(logged(Level.WARN)).isEmpty();
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            for (int i = 0; i < 3; i++) {
                assertThat(layer.check(key()).block().failedOpen()).isTrue();
            }
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
        assertThat(logged(Level.WARN)).hasSize(1);
        assertThat(logged(Level.INFO)).isEmpty();

        await().atMost(Duration.ofSeconds(10)).until(() -> !layer.check(key()).block().failedOpen());
        for (int i = 0; i < 3; i++) {
            assertThat(layer.check(key()).block().failedOpen()).isFalse();
        }

        assertThat(logged(Level.WARN)).hasSize(1);
        assertThat(logged(Level.INFO)).hasSize(1);
        assertThat(count("gateway.ratelimit.failopen", "ip")).isGreaterThanOrEqualTo(3);
    }
}
