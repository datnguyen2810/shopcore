package io.github.datnguyen2810.shopcore.auth.ratelimit;

import io.github.datnguyen2810.shopcore.common.exception.ErrorCode;
import lombok.Getter;

/** Không kiểm tra được giới hạn: trả HTTP 503, giữ nguyên nhân lỗi để chẩn đoán nội bộ. */
@Getter
public class LoginRateLimitUnavailableException extends RuntimeException {

    private final ErrorCode errorCode = ErrorCode.LOGIN_RATE_LIMIT_UNAVAILABLE;

    public LoginRateLimitUnavailableException(Throwable cause) {
        super(ErrorCode.LOGIN_RATE_LIMIT_UNAVAILABLE.getDefaultMessage(), cause);
    }
}
