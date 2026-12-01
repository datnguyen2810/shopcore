package io.github.datnguyen2810.shopcore.auth.ratelimit;

import io.github.datnguyen2810.shopcore.auth.AuthController;
import io.github.datnguyen2810.shopcore.auth.AuthService;
import io.github.datnguyen2810.shopcore.auth.dto.LoginResponse;
import io.github.datnguyen2810.shopcore.common.exception.GlobalExceptionHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class LoginRateLimitIntegrationTest {

    private static GenericContainer<?> redis;
    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate template;

    @Mock
    private AuthService authService;

    private String prefix;
    private SimpleMeterRegistry registry;
    private LoginRateLimiter limiter;
    private MockMvc mvc;

    @BeforeAll
    static void startRedis() {
        redis = new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);
        redis.start();
        var clientConfig = LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500)).build();
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)), clientConfig);
        connectionFactory.afterPropertiesSet();
        template = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void stopRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
        if (redis != null) {
            redis.stop();
        }
    }

    @BeforeEach
    void setUp() {
        prefix = "test:login:" + UUID.randomUUID();
        registry = new SimpleMeterRegistry();
        limiter = limiter(4, 3, Duration.ofMinutes(10));
        mvc = MockMvcBuilders.standaloneSetup(new AuthController(authService, limiter))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new LoginIpRateLimitFilter(limiter, JsonMapper.builder().findAndAddModules().build()))
                .build();
    }

    @AfterEach
    void cleanUp() {
        var keys = template.keys(prefix + ":*");
        if (keys != null && !keys.isEmpty()) {
            template.delete(keys);
        }
        registry.close();
    }

    @Test
    void login_whenUsernameLimitIsReached_keepsConsumedIpAndDoesNotResetOnSuccess() throws Exception {
        when(authService.login(any())).thenThrow(new BadCredentialsException("Invalid credentials"))
                .thenReturn(LoginResponse.builder().accessToken("test-token").build());

        mvc.perform(login("203.0.113.10", "admin")).andExpect(status().isUnauthorized());
        mvc.perform(login("203.0.113.10", "admin")).andExpect(status().isOk());
        mvc.perform(login("203.0.113.10", "admin")).andExpect(status().isOk());
        String usernameKey = singleKey("ip-user");
        long ttlBefore = template.getExpire(usernameKey, TimeUnit.MILLISECONDS);

        mvc.perform(login("203.0.113.10", "admin")).andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));

        assertThat(template.opsForZSet().zCard(usernameKey)).isEqualTo(3L);
        assertThat(template.opsForZSet().zCard(singleKey("ip"))).isEqualTo(4L);
        assertThat(template.getExpire(usernameKey, TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(ttlBefore);
        verify(authService, times(3)).login(any());
    }

    @Test
    void login_whenInvalidBodiesExhaustIpLimit_blocksBeforeParsing() throws Exception {
        for (int i = 0; i < 4; i++) {
            mvc.perform(login("203.0.113.10", "admin").content("{"))
                    .andExpect(status().isBadRequest());
        }

        mvc.perform(login("203.0.113.10", "admin").content("{"))
                .andExpect(status().isTooManyRequests());

        assertThat(template.opsForZSet().zCard(singleKey("ip"))).isEqualTo(4L);
        assertThat(template.keys(prefix + ":ip-user:*")).isEmpty();
        verifyNoInteractions(authService);
    }

    @Test
    void login_whenForwardedHeadersChange_stillLimitsRemoteIp() throws Exception {
        when(authService.login(any())).thenReturn(LoginResponse.builder().build());
        for (int i = 0; i < 4; i++) {
            mvc.perform(login("203.0.113.10", "user" + i)).andExpect(status().isOk());
        }

        mvc.perform(login("203.0.113.10", "other").header("X-Forwarded-For", "9.9.9.9")
                        .header("Forwarded", "for=9.9.9.9"))
                .andExpect(status().isTooManyRequests());
        mvc.perform(login("203.0.113.11", "other")).andExpect(status().isOk());
    }

    @Test
    void consume_whenTwoInstancesRace_allowsExactlyCapacity() throws Exception {
        LoginRateLimiter first = limiter(5, 5, Duration.ofMinutes(10));
        LoginRateLimiter second = limiter(5, 5, Duration.ofMinutes(10));
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 15; i++) {
                LoginRateLimiter target = i % 2 == 0 ? first : second;
                results.add(executor.submit(() -> {
                    start.await();
                    try {
                        target.consumeIpOrThrow("203.0.113.10");
                        return 1;
                    } catch (LoginRateLimitExceededException exception) {
                        return 0;
                    }
                }));
            }
            start.countDown();
            int accepted = 0;
            for (Future<Integer> result : results) {
                accepted += result.get(5, TimeUnit.SECONDS);
            }
            assertThat(accepted).isEqualTo(5);
        }
        assertThat(template.opsForZSet().zCard(singleKey("ip"))).isEqualTo(5L);
    }

    @Test
    void script_whenEntriesReachCutoff_removesInclusiveBoundaryAndKeepsRecentEntry() throws Exception {
        String key = prefix + ":boundary";
        long now = 1_700_000_000_000L;
        template.opsForZSet().add(key, "old", now - 60_001);
        template.opsForZSet().add(key, "boundary", now - 60_000);
        template.opsForZSet().add(key, "recent", now - 1000);

        List<?> result = executeAtFixedTime(key, 2, 60_000, "new");

        assertThat(result).isEqualTo(List.of(1L, 0L));
        assertThat(template.opsForZSet().range(key, 0, -1)).containsExactly("recent", "new");
        assertThat(executeAtFixedTime(key, 2, 60_000, "blocked")).isEqualTo(List.of(0L, 59_000L));
    }

    @Test
    void script_whenRequestsShareTimestamp_recordsEachUniqueMember() throws Exception {
        String key = prefix + ":same-time";

        assertThat(executeAtFixedTime(key, 2, 60_000, UUID.randomUUID().toString())).isEqualTo(List.of(1L, 0L));
        assertThat(executeAtFixedTime(key, 2, 60_000, UUID.randomUUID().toString())).isEqualTo(List.of(1L, 0L));
        assertThat(executeAtFixedTime(key, 2, 60_000, UUID.randomUUID().toString())).isEqualTo(List.of(0L, 60_000L));
        assertThat(template.opsForZSet().zCard(key)).isEqualTo(2L);
    }

    @Test
    void script_whenLimitIsReduced_waitsUntilEnoughEntriesExpire() throws Exception {
        String key = prefix + ":reduced-limit";
        for (int i = 1; i <= 5; i++) {
            template.opsForZSet().add(key, "request" + i, 1_700_000_000_000L - i * 1000);
        }

        assertThat(executeAtFixedTime(key, 3, 60_000, "blocked")).isEqualTo(List.of(0L, 57_000L));
    }

    @Test
    void consume_whenWindowExpires_allowsNewAttemptAndExpiresIdleKey() {
        LoginRateLimiter shortWindow = limiter(1, 1, Duration.ofMillis(300));
        shortWindow.consumeIpOrThrow("203.0.113.10");

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThatCode(() -> shortWindow.consumeIpOrThrow("203.0.113.10")).doesNotThrowAnyException());
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(template.keys(prefix + ":*")).isEmpty());
    }

    @Test
    void consume_whenScriptCacheIsFlushed_reloadsScriptAutomatically() {
        limiter.consumeIpOrThrow("203.0.113.10");
        try (var connection = connectionFactory.getConnection()) {
            connection.scriptingCommands().scriptFlush();
        }

        assertThatCode(() -> limiter.consumeIpOrThrow("203.0.113.10")).doesNotThrowAnyException();
    }

    @Test
    void consume_whenRedisRunsOutOfMemory_failsClosedAndRecovers() throws Exception {
        assertThat(redis.execInContainer("redis-cli", "CONFIG", "SET", "maxmemory-policy", "noeviction")
                .getStdout().trim()).isEqualTo("OK");
        assertThat(redis.execInContainer("redis-cli", "CONFIG", "SET", "maxmemory", "1")
                .getStdout().trim()).isEqualTo("OK");
        try {
            assertThatThrownBy(() -> limiter.consumeIpOrThrow("203.0.113.10"))
                    .isInstanceOf(LoginRateLimitUnavailableException.class);
        } finally {
            redis.execInContainer("redis-cli", "CONFIG", "SET", "maxmemory", "0");
        }
        assertThatCode(() -> limiter.consumeIpOrThrow("203.0.113.10")).doesNotThrowAnyException();
    }

    @Test
    void consume_whenRedisStopsResponding_timesOutAndRecovers() throws Exception {
        limiter.consumeIpOrThrow("203.0.113.10");
        assertThat(redis.execInContainer("redis-cli", "CLIENT", "PAUSE", "3000", "ALL")
                .getStdout().trim()).isEqualTo("OK");
        try {
            assertThatThrownBy(() -> limiter.consumeIpOrThrow("203.0.113.11"))
                    .isInstanceOf(LoginRateLimitUnavailableException.class);
        } finally {
            await().atMost(Duration.ofSeconds(5)).ignoreExceptions().until(() -> {
                try (var connection = connectionFactory.getConnection()) {
                    return "PONG".equals(connection.ping());
                }
            });
        }
        assertThatCode(() -> limiter.consumeIpOrThrow("203.0.113.12")).doesNotThrowAnyException();
    }

    private LoginRateLimiter limiter(int ipLimit, int usernameLimit, Duration window) {
        return new LoginRateLimiter(template, new LoginRateLimitProperties(true, prefix,
                new LoginRateLimitProperties.Tier(ipLimit, window),
                new LoginRateLimitProperties.Tier(usernameLimit, window)), registry);
    }

    private String singleKey(String tier) {
        var keys = template.keys(prefix + ":" + tier + ":*");
        assertThat(keys).hasSize(1);
        return keys.iterator().next();
    }

    private List<?> executeAtFixedTime(String key, int limit, long windowMillis, String member) throws Exception {
        String source = new ClassPathResource("redis/login-rate-limit.lua").getContentAsString(StandardCharsets.UTF_8);
        String clockStatement = "local clock = redis.call('TIME')";
        assertThat(source.split(java.util.regex.Pattern.quote(clockStatement), -1)).hasSize(2);
        String fixture = source.replace(clockStatement, "local clock = {'1700000000', '0'}");
        return template.execute(new DefaultRedisScript<>(fixture, List.class), List.of(key),
                Integer.toString(limit), Long.toString(windowMillis), member);
    }

    private MockHttpServletRequestBuilder login(String ip, String username) {
        return post("/api/v1/auth/login").servletPath("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"secret\"}")
                .with(request -> {
                    request.setRemoteAddr(ip);
                    return request;
                });
    }
}
