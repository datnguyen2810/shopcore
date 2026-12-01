package io.github.datnguyen2810.shopcore.auth.ratelimit;

import io.github.datnguyen2810.shopcore.common.exception.ErrorCode;
import lombok.Getter;

/** Hết lượt đăng nhập: trả HTTP 429 và thời gian chờ qua header Retry-After. */
@Getter
public class LoginRateLimitExceededException extends RuntimeException {

    private final ErrorCode errorCode = ErrorCode.LOGIN_RATE_LIMIT_EXCEEDED;
    private final long retryAfterSeconds;

    public LoginRateLimitExceededException(long retryAfterSeconds) {
        super(ErrorCode.LOGIN_RATE_LIMIT_EXCEEDED.getDefaultMessage());
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }
}
