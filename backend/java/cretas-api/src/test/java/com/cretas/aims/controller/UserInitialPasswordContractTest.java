package com.cretas.aims.controller;

import com.cretas.aims.entity.User;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.mapper.UserMapper;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.impl.UserServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class UserInitialPasswordContractTest {
    private static final AuthenticatedActor HR =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F006", "hr_admin");
    private final UserRepository users = mock(UserRepository.class);
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var actor = new User();
        actor.setFactoryId("F006");
        actor.setRoleCode("hr_admin");
        actor.setIsActive(true);
        when(users.findByIdAndFactoryId(1L, "F006")).thenReturn(java.util.Optional.of(actor));
        var service = new UserServiceImpl(users, mock(FactoryRepository.class), new UserMapper(),
                passwordEncoder, mock(ExcelUtil.class));
        mvc = MockMvcBuilders.standaloneSetup(new UserController(service, null, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void requiresAnExplicitInitialPassword(String password) throws Exception {
        assertRejected(password, "INITIAL_PASSWORD_REQUIRED", "user.initialPasswordRequired");
    }

    @Test
    void rejectsTheRetiredSharedPassword() throws Exception {
        assertRejected("123456", "INITIAL_PASSWORD_SHARED", "user.initialPasswordShared");
    }

    @Test
    void storesTheHashOfTheSuppliedPassword() throws Exception {
        String password = "Example!Pass9";
        when(users.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));
        mvc.perform(post("/api/mobile/F006/users").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, HR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(userBody(password)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("qa_password"));
        var saved = ArgumentCaptor.forClass(User.class);
        verify(users).save(saved.capture());
        assertThat(saved.getValue().getFactoryId()).isEqualTo("F006");
        assertThat(passwordEncoder.matches(password, saved.getValue().getPasswordHash())).isTrue();
    }

    private void assertRejected(String password, String code, String messageKey) throws Exception {
        mvc.perform(post("/api/mobile/F006/users").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, HR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(userBody(password)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value(code))
                .andExpect(jsonPath("$.message").value(ErrorMessages.text(messageKey)));
        org.mockito.Mockito.verify(users, org.mockito.Mockito.never()).save(any(User.class));
    }

    private String userBody(String password) throws Exception {
        Map<String, String> body = new HashMap<>(Map.of("username", "qa_password", "roleCode", "operator"));
        if (password != null) {
            body.put("password", password);
        }
        return mapper.writeValueAsString(body);
    }
}
