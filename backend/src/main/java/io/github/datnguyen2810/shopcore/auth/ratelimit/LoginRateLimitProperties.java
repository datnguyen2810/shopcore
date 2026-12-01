package io.github.datnguyen2810.shopcore.auth.ratelimit;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/** Cấu hình bật/tắt và ngưỡng cho hai tầng giới hạn đăng nhập trong application.yml. */
@ConfigurationProperties(prefix = "app.rate-limit.login")
@Validated
public record LoginRateLimitProperties(
        boolean enabled,
        @NotBlank String keyPrefix,
        @Valid @NotNull Tier ip,
        @Valid @NotNull Tier ipUsername
) {
    /** Mỗi tầng cho phép tối đa limit lượt trong khoảng window tính ngược từ hiện tại. */
    public record Tier(@Min(1) int limit, @NotNull Duration window) {
        public Tier {
            // Redis lưu timestamp và TTL theo mili giây, nên window phải đạt độ chính xác này.
            if (window != null && window.toMillis() < 1) {
                throw new IllegalArgumentException("Login rate limit window must be at least 1 ms");
            }
        }
    }
}
