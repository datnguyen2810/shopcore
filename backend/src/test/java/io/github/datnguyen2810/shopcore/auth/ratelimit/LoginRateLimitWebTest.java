package io.github.datnguyen2810.shopcore.auth.ratelimit;

import io.github.datnguyen2810.shopcore.auth.AuthController;
import io.github.datnguyen2810.shopcore.auth.AuthService;
import io.github.datnguyen2810.shopcore.auth.dto.LoginResponse;
import io.github.datnguyen2810.shopcore.auth.security.JwtAccessDeniedHandler;
import io.github.datnguyen2810.shopcore.auth.security.JwtAuthenticationEntryPoint;
import io.github.datnguyen2810.shopcore.auth.security.SecurityConfig;
import io.github.datnguyen2810.shopcore.common.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AuthController.class)
@Import({SecurityConfig.class, JwtAuthenticationEntryPoint.class, JwtAccessDeniedHandler.class,
        GlobalExceptionHandler.class})
class LoginRateLimitWebTest {

    private static final String IP = "203.0.113.10";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private LoginRateLimiter limiter;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Test
    void login_whenValid_checksBothTiersBeforeAuthenticating() throws Exception {
        when(authService.login(any())).thenReturn(LoginResponse.builder().accessToken("test-token").build());

        mvc.perform(login().content("{\"username\":\"  Admin_01 \",\"password\":\"secret\"}")
                        .header("X-Forwarded-For", "9.9.9.9").header("Forwarded", "for=9.9.9.9"))
                .andExpect(status().isOk());

        var order = inOrder(limiter, authService);
        order.verify(limiter).consumeIpOrThrow(IP);
        order.verify(limiter).consumeIpUsernameOrThrow(IP, "admin_01");
        order.verify(authService).login(any());
        verifyNoMoreInteractions(limiter, authService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"username\":\"??\",\"password\":\"secret\"}"})
    void login_whenBodyIsInvalid_onlyChecksIp(String body) throws Exception {
        mvc.perform(login().content(body)).andExpect(status().isBadRequest());

        verify(limiter).consumeIpOrThrow(IP);
        verifyNoMoreInteractions(limiter);
        verifyNoInteractions(authService);
    }

    @ParameterizedTest
    @CsvSource({"ip,429", "username,429", "ip,503", "username,503"})
    void login_whenLimited_returnsErrorWithoutAuthenticating(String tier, int httpStatus) throws Exception {
        RuntimeException error = httpStatus == 429
                ? new LoginRateLimitExceededException(12)
                : new LoginRateLimitUnavailableException(new DataAccessResourceFailureException("Redis unavailable"));
        if (tier.equals("ip")) {
            doThrow(error).when(limiter).consumeIpOrThrow(IP);
        } else {
            doThrow(error).when(limiter).consumeIpUsernameOrThrow(IP, "admin");
        }

        var result = mvc.perform(login().content("{\"username\":\"admin\",\"password\":\"secret\"}"))
                .andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.status").value(httpStatus))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"))
                .andExpect(jsonPath("$.timestamp").exists())
                .andExpect(jsonPath("$.errorCode").value(httpStatus == 429
                        ? "LOGIN_RATE_LIMIT_EXCEEDED" : "LOGIN_RATE_LIMIT_UNAVAILABLE"));
        if (httpStatus == 429) {
            result.andExpect(header().string("Retry-After", "12"));
        } else {
            result.andExpect(header().doesNotExist("Retry-After"))
                    .andExpect(jsonPath("$.message").value("Login rate limiting service is temporarily unavailable"));
        }

        verify(limiter).consumeIpOrThrow(IP);
        if (tier.equals("username")) {
            verify(limiter).consumeIpUsernameOrThrow(IP, "admin");
        }
        verifyNoMoreInteractions(limiter);
        verifyNoInteractions(authService);
    }

    @Test
    void login_whenCredentialsAreWrong_countsBothTiersAndReturns401() throws Exception {
        when(authService.login(any())).thenThrow(new BadCredentialsException("Invalid username or password"));

        mvc.perform(login().content("{\"username\":\"admin\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized());

        verify(limiter).consumeIpOrThrow(IP);
        verify(limiter).consumeIpUsernameOrThrow(IP, "admin");
    }

    @Test
    void register_whenBodyIsInvalid_doesNotRunLoginLimiter() throws Exception {
        mvc.perform(post("/api/v1/auth/register").servletPath("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(limiter, authService);
    }

    private MockHttpServletRequestBuilder login() {
        return post("/api/v1/auth/login").servletPath("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .with(request -> {
                    request.setRemoteAddr(IP);
                    return request;
                });
    }
}
