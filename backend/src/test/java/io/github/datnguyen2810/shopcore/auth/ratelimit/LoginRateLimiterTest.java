package io.github.datnguyen2810.shopcore.auth.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LoginRateLimiterTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    private SimpleMeterRegistry registry;
    private LoginRateLimiter limiter;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        limiter = new LoginRateLimiter(redisTemplate, properties(true), registry);
    }

    @Test
    void consume_whenDisabled_doesNotCallRedis() {
        limiter = new LoginRateLimiter(redisTemplate, properties(false), registry);

        limiter.consumeIpOrThrow("203.0.113.10");
        limiter.consumeIpUsernameOrThrow("203.0.113.10", "admin");

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void consumeIp_whenAllowed_hashesIdentityAndUsesConfiguredWindow() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(1L, 0L));

        limiter.consumeIpOrThrow("203.0.113.10");

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate).execute(any(RedisScript.class), keys.capture(), eq("20"), eq("60000"), anyString());
        assertThat(keys.getValue()).singleElement().asString()
                .matches("test:login:ip:[a-f0-9]{64}")
                .doesNotContain("203.0.113.10");
        assertThat(registry.get("shopcore.auth.login.rate_limit").tags("tier", "ip", "outcome", "allowed")
                .counter().count()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"1,1", "999,1", "1000,1", "1001,2"})
    void consumeUsername_whenBlocked_roundsRetryAfterUp(long waitMillis, long expectedSeconds) {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(0L, waitMillis));

        assertThatThrownBy(() -> limiter.consumeIpUsernameOrThrow("203.0.113.10", "admin"))
                .isInstanceOfSatisfying(LoginRateLimitExceededException.class,
                        exception -> assertThat(exception.getRetryAfterSeconds()).isEqualTo(expectedSeconds));
        verify(redisTemplate).execute(any(RedisScript.class), anyList(), eq("5"), eq("300000"), anyString());
        assertThat(registry.get("shopcore.auth.login.rate_limit").tags("tier", "ip_username", "outcome", "blocked")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void consume_whenRedisFails_keepsCauseAndUsesGenericMessage() {
        var cause = new DataAccessResourceFailureException("private Redis connection details");
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                .thenThrow(cause);

        assertThatThrownBy(() -> limiter.consumeIpOrThrow("203.0.113.10"))
                .isInstanceOf(LoginRateLimitUnavailableException.class)
                .hasCause(cause)
                .hasMessage("Login rate limiting service is temporarily unavailable");
    }

    @ParameterizedTest
    @MethodSource("invalidResults")
    void consume_whenScriptResultIsInvalid_failsClosed(List<?> result) {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(result);

        assertThatThrownBy(() -> limiter.consumeIpOrThrow("203.0.113.10"))
                .isInstanceOf(LoginRateLimitUnavailableException.class);
    }

    static Stream<List<?>> invalidResults() {
        return Stream.of(null, List.of(), List.of(1L), List.of(2L, 0L), List.of(1L, 1L),
                List.of(0L, 0L), List.of(0L, -1L), List.of("1", 0L), List.of(1.5, 0L),
                Arrays.asList(null, 0L));
    }

    @ParameterizedTest
    @CsvSource({"limit,0", "window,0ms", "window,-1s", "window,1ns"})
    void properties_whenTierIsInvalid_failsStartup(String field, String value) {
        new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class)
                .withPropertyValues("app.rate-limit.login.enabled=true",
                        "app.rate-limit.login.key-prefix=test:login",
                        "app.rate-limit.login.ip.limit=20", "app.rate-limit.login.ip.window=1m",
                        "app.rate-limit.login.ip-username.limit=5", "app.rate-limit.login.ip-username.window=5m")
                .withPropertyValues("app.rate-limit.login.ip." + field + "=" + value)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void properties_whenWindowsAreValid_bindsFiveMinuteUsernameWindow() {
        new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class)
                .withPropertyValues("app.rate-limit.login.enabled=true",
                        "app.rate-limit.login.key-prefix=test:login",
                        "app.rate-limit.login.ip.limit=20", "app.rate-limit.login.ip.window=1m",
                        "app.rate-limit.login.ip-username.limit=5", "app.rate-limit.login.ip-username.window=5m")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThatCode(() -> context.getBean(LoginRateLimitProperties.class)).doesNotThrowAnyException();
                    assertThat(context.getBean(LoginRateLimitProperties.class).ipUsername().window())
                            .isEqualTo(Duration.ofMinutes(5));
                });
    }

    private LoginRateLimitProperties properties(boolean enabled) {
        return new LoginRateLimitProperties(enabled, "test:login",
                new LoginRateLimitProperties.Tier(20, Duration.ofMinutes(1)),
                new LoginRateLimitProperties.Tier(5, Duration.ofMinutes(5)));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(LoginRateLimitProperties.class)
    static class PropertiesConfiguration {
    }
}
