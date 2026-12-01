package io.github.datnguyen2810.shopcore.auth.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Giới hạn đăng nhập theo cửa sổ thời gian trượt.
 * Lua xử lý việc xóa lượt cũ, đếm và ghi lượt mới trong một thao tác nguyên tử trên Redis.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LoginRateLimiter {

    private static final String METRIC_NAME = "shopcore.auth.login.rate_limit";
    // Dùng lại script để Spring không phải tính lại SHA-1 ở mỗi request.
    private static final DefaultRedisScript<List> SCRIPT = createScript();

    private final StringRedisTemplate redisTemplate;
    private final LoginRateLimitProperties properties;
    private final MeterRegistry meterRegistry;

    /** Ghi nhận một lượt theo IP nếu còn chỗ; nếu hết lượt hoặc Redis lỗi thì ném exception. */
    public void consumeIpOrThrow(String clientIp) {
        if (!properties.enabled()) {
            return;
        }
        consume("ip", key("ip", clientIp), properties.ip());
    }

    // LoginRequest đã chuẩn hóa username trước validation và trước khi gọi method này.
    public void consumeIpUsernameOrThrow(String clientIp, String normalizedUsername) {
        if (!properties.enabled()) {
            return;
        }
        // Ký tự phân cách tránh nhập nhằng khi ghép IP với username để tạo key.
        consume("ip_username", key("ip-user", clientIp + "\0" + normalizedUsername), properties.ipUsername());
    }

    private void consume(String tierName, String redisKey, LoginRateLimitProperties.Tier tier) {
        List<?> result;
        try {
            // Script lấy giờ từ Redis; UUID phân biệt các lượt đến cùng một mili giây.
            result = redisTemplate.execute(
                    SCRIPT,
                    List.of(redisKey),
                    Integer.toString(tier.limit()),
                    Long.toString(tier.window().toMillis()),
                    UUID.randomUUID().toString()
            );
        } catch (DataAccessException exception) {
            // Dừng đăng nhập khi không kiểm tra được giới hạn, không tự cho qua hoặc retry.
            throw unavailable(tierName, exception);
        }

        // Hợp đồng Lua: [1, 0] là được phép; [0, thời gian chờ tính bằng ms] là bị chặn.
        // Kết quả sai cấu trúc cũng được xem là lỗi dịch vụ, không mặc định cho qua.
        if (result == null || result.size() != 2
                || !(result.get(0) instanceof Long allowed)
                || !(result.get(1) instanceof Long waitMillis)
                || (allowed != 0 && allowed != 1)
                || (allowed == 1 && waitMillis != 0)
                || (allowed == 0 && waitMillis <= 0)) {
            throw unavailable(tierName, new IllegalStateException("Invalid login rate limit script result"));
        }

        if (allowed == 0) {
            incrementMetric(tierName, "blocked");
            // Retry-After dùng giây nguyên, làm tròn lên để client không thử lại quá sớm.
            long retryAfterSeconds = waitMillis / 1000 + (waitMillis % 1000 == 0 ? 0 : 1);
            throw new LoginRateLimitExceededException(retryAfterSeconds);
        }
        incrementMetric(tierName, "allowed");
    }

    private LoginRateLimitUnavailableException unavailable(String tierName, Exception cause) {
        incrementMetric(tierName, "unavailable");
        log.warn("Login rate limiter unavailable: tier={}", tierName, cause);
        return new LoginRateLimitUnavailableException(cause);
    }

    private void incrementMetric(String tierName, String outcome) {
        // Chỉ dùng nhãn cố định; không tạo một chuỗi metric riêng cho từng IP hoặc username.
        meterRegistry.counter(METRIC_NAME, "tier", tierName, "outcome", outcome).increment();
    }

    private String key(String tierName, String identity) {
        try {
            // Không lưu trực tiếp IP hoặc username trong tên key Redis.
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            return properties.keyPrefix() + ":" + tierName + ":" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    private static DefaultRedisScript<List> createScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("redis/login-rate-limit.lua"));
        script.setResultType(List.class);
        return script;
    }
}
