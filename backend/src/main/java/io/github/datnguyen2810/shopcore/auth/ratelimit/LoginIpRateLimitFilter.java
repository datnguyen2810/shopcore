package io.github.datnguyen2810.shopcore.auth.ratelimit;

import io.github.datnguyen2810.shopcore.common.exception.ErrorCode;
import io.github.datnguyen2810.shopcore.common.response.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Kiểm tra giới hạn theo IP trước khi Spring đọc body và xác thực đăng nhập.
 * Chỉ đăng ký trong SecurityFilterChain; không thêm @Component để tránh chạy ở hai vị trí.
 */
@RequiredArgsConstructor
public class LoginIpRateLimitFilter extends OncePerRequestFilter {

    private final LoginRateLimiter rateLimiter;
    private final JsonMapper jsonMapper;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Giới hạn này chỉ áp dụng cho POST login, không ảnh hưởng register hoặc refresh.
        return !HttpMethod.POST.matches(request.getMethod())
                || !"/api/v1/auth/login".equals(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        try {
            rateLimiter.consumeIpOrThrow(request.getRemoteAddr());
        } catch (LoginRateLimitExceededException exception) {
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(exception.getRetryAfterSeconds()));
            writeErrorResponse(request, response, exception.getErrorCode());
            return;
        } catch (LoginRateLimitUnavailableException exception) {
            writeErrorResponse(request, response, exception.getErrorCode());
            return;
        }

        // Đặt ngoài try/catch để không bắt nhầm lỗi từ controller hoặc các filter phía sau.
        filterChain.doFilter(request, response);
    }

    private void writeErrorResponse(HttpServletRequest request, HttpServletResponse response, ErrorCode errorCode)
            throws IOException {
        // Lỗi ở filter xảy ra trước MVC nên phải tự ghi JSON, thay vì chờ @RestControllerAdvice.
        response.setStatus(errorCode.getStatus().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        ErrorResponse body = ErrorResponse.builder()
                .status(errorCode.getStatus().value())
                .message(errorCode.getDefaultMessage())
                .errorCode(errorCode.name())
                .path(request.getRequestURI())
                .timestamp(Instant.now())
                .build();
        jsonMapper.writeValue(response.getOutputStream(), body);
    }
}
