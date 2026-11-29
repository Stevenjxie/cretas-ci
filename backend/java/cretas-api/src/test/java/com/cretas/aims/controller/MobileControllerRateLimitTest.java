package com.cretas.aims.controller;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.annotation.RateLimit;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.service.MobileService;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MobileControllerRateLimitTest {

    @Test
    void unifiedLoginDeclaresIpRateLimit() throws Exception {
        Method method = MobileController.class.getDeclaredMethod("unifiedLogin", MobileDTO.LoginRequest.class,
                jakarta.servlet.http.HttpServletRequest.class, jakarta.servlet.http.HttpServletResponse.class);

        assertThat(method.getAnnotation(RateLimit.class)).isNotNull()
                .extracting(RateLimit::limitType).isEqualTo(RateLimit.LimitType.IP);
    }

    @Test
    void recoveryControllerLogsOnlyMaskedPhoneNumbers() throws Exception {
        var service = mock(MobileService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new MobileController(service, null, null, null)).build();
        var logger = (Logger) LoggerFactory.getLogger(MobileController.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            mvc.perform(post("/api/mobile/auth/send-verification-code").contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"phoneNumber":"13800138001","verificationType":"password_reset"}
                            """)).andExpect(status().isOk());
            mvc.perform(post("/api/mobile/auth/verify-reset-code").contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"phoneNumber":"13800138001","verificationCode":"123456"}
                            """)).andExpect(status().isOk());
            mvc.perform(post("/api/mobile/auth/forgot-password").contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"phoneNumber":"13800138001","resetToken":"fixture","newPassword":"Sample-Password1"}
                            """)).andExpect(status().isOk());

            verify(service).sendVerificationCode(any());
            verify(service).verifyResetCode(any());
            verify(service).forgotPassword(any());
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .hasSize(3)
                    .allSatisfy(message -> assertThat(message).contains("138****8001").doesNotContain("13800138001"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void demoLoginIsIpRateLimited() throws Exception {
        Method method = MobileController.class.getDeclaredMethod(
                "demoLogin",
                String.class,
                jakarta.servlet.http.HttpServletRequest.class,
                jakarta.servlet.http.HttpServletResponse.class
        );

        RateLimit rateLimit = method.getAnnotation(RateLimit.class);

        assertThat(rateLimit).isNotNull();
        assertThat(rateLimit.count()).isEqualTo(20);
        assertThat(rateLimit.period()).isEqualTo(60);
        assertThat(rateLimit.limitType()).isEqualTo(RateLimit.LimitType.IP);
    }
}
