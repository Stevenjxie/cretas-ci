package com.cretas.aims.service.notify.impl;

import com.cretas.aims.controller.NotifyTemplateController;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.notify.NotifyChannel;
import com.cretas.aims.entity.notify.NotifyLog;
import com.cretas.aims.entity.notify.NotifyStatus;
import com.cretas.aims.entity.notify.NotifyTemplate;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.notify.NotifyLogRepository;
import com.cretas.aims.repository.notify.NotifyTemplateRepository;
import com.cretas.aims.service.notify.NotifySenderRegistry;
import com.cretas.aims.service.notify.TemplateEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SEC-C: 邮件收件人编号来自请求体 (测试发送接口 / AI notify_send / 审批流通知节点), 只能发给本厂账号。
 * 真接口 {@code POST /notify/templates/test-send} → 真 {@link NotifySenderRegistry} → 真 {@link EmailSender}。
 */
@DisplayName("SEC-C 邮件只发本厂账号")
class EmailSenderFactoryRecipientContractTest {

    private static final String FACTORY = "F006";

    private final JavaMailSender mail = mock(JavaMailSender.class);
    private final NotifyLogRepository logs = mock(NotifyLogRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        NotifyTemplateRepository templates = mock(NotifyTemplateRepository.class);
        when(templates.findByFactoryIdAndTemplateCode(FACTORY, "QA_MAIL")).thenReturn(Optional.of(
                NotifyTemplate.builder().id(UUID.randomUUID()).factoryId(FACTORY).templateCode("QA_MAIL")
                        .title("标题").bodyTemplate("正文").channels(List.of(NotifyChannel.EMAIL)).build()));
        user(61L, FACTORY, "mine@example.com");
        user(62L, "F001", "other-factory@example.com");

        EmailSender sender = new EmailSender();
        ReflectionTestUtils.setField(sender, "mailSender", mail);
        ReflectionTestUtils.setField(sender, "templateRepository", templates);
        ReflectionTestUtils.setField(sender, "logRepository", logs);
        ReflectionTestUtils.setField(sender, "templateEngine", new TemplateEngine());
        ReflectionTestUtils.setField(sender, "userRepository", users);
        ReflectionTestUtils.setField(sender, "smtpHost", "smtp.example.com");
        ReflectionTestUtils.setField(sender, "smtpUsername", "notify@cretas.example");
        ReflectionTestUtils.setField(sender, "fromAddress", "notify@cretas.example");
        NotifySenderRegistry registry = new NotifySenderRegistry();
        ReflectionTestUtils.setField(registry, "senders", List.of(sender));
        mvc = MockMvcBuilders.standaloneSetup(new NotifyTemplateController(templates, registry))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private void user(long id, String factoryId, String email) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(factoryId);
        user.setUsername("u" + id);
        user.setEmail(email);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, factoryId)).thenReturn(Optional.of(user));
    }

    private ResultActions send(String recipients) throws Exception {
        return mvc.perform(post("/api/mobile/F006/notify/templates/test-send").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"templateCode\":\"QA_MAIL\",\"recipientUserIds\":" + recipients + "}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("阳性: 本厂账号照常收到一封, 日志 SENT")
    void sendsToOwnFactoryUser() throws Exception {
        send("[61]").andExpect(jsonPath("$.data.sentCount").value(1));

        ArgumentCaptor<SimpleMailMessage> sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mail, times(1)).send(sent.capture());
        assertThat(sent.getValue().getTo()).containsExactly("mine@example.com");
    }

    @Test
    @DisplayName("别厂账号: 一封都不发, 日志 FAILED 写明不属于本工厂, 不带出对方姓名 / 邮箱")
    void neverSendsToAnotherFactorysUser() throws Exception {
        send("[62]").andExpect(jsonPath("$.data.sentCount").value(0))
                .andExpect(jsonPath("$.data.failedCount").value(1));

        verify(mail, never()).send(any(SimpleMailMessage.class));
        ArgumentCaptor<NotifyLog> row = ArgumentCaptor.forClass(NotifyLog.class);
        verify(logs).save(row.capture());
        assertThat(row.getValue().getStatus()).isEqualTo(NotifyStatus.FAILED);
        assertThat(row.getValue().getErrorMsg()).contains("不属于本工厂").doesNotContain("u62", "other-factory");
    }

    @Test
    @DisplayName("混发: 本厂的照发, 别厂的那个失败, 不互相影响")
    void mixedRecipientsOnlyReachOwnFactory() throws Exception {
        send("[62,61]").andExpect(jsonPath("$.data.sentCount").value(1));

        ArgumentCaptor<SimpleMailMessage> sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mail, times(1)).send(sent.capture());
        assertThat(sent.getValue().getTo()).containsExactly("mine@example.com");
    }
}
