package com.cretas.aims.controller;

import com.cretas.aims.config.EnumCoercionJacksonConfig;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.UserMapper;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserAuthorizationState;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.impl.UserServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B270: 已安装的 RN 旧包建号送 {@code realName} / {@code role}，后端必须认成 fullName / roleCode。
 * ObjectMapper 取自 Spring 上下文（与 {@code @RequestBody} 实际使用的同一个），不是 {@code new ObjectMapper()}。
 * 持久层用 mock UserRepository 捕获 save 的实体；真实 JPA 落库不在本类范围。
 */
@SpringBootTest(classes = {JacksonAutoConfiguration.class, EnumCoercionJacksonConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
class MobileUserCreateFieldAliasContractTest {
    private static final AuthenticatedActor HR =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F006", "hr_admin");

    @Autowired
    private ObjectMapper objectMapper;

    private UserRepository users;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        when(users.save(any(User.class))).thenAnswer(call -> call.getArgument(0));
        when(users.findAuthorizationState(1L, "F006"))
                .thenReturn(Optional.of(new UserAuthorizationState("hr_admin", true)));
        var service = new UserServiceImpl(users, mock(FactoryRepository.class), new UserMapper(),
                mock(PasswordEncoder.class), mock(ExcelUtil.class));
        mvc = MockMvcBuilders.standaloneSetup(new UserController(service, null, null))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void legacyRealNameAndRoleAreSavedAsFullNameAndRoleCode() throws Exception {
        create("""
                {"username":"legacy_user","password":"Fixture!Pass9","realName":"旧版员工","role":"operator"}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fullName").value("旧版员工"))
                .andExpect(jsonPath("$.data.roleCode").value("operator"));
        assertSaved("旧版员工", "operator");
    }

    @Test
    void canonicalFullNameAndRoleCodeStillWork() throws Exception {
        create("""
                {"username":"new_user","password":"Fixture!Pass9","fullName":"新版员工","roleCode":"operator"}
                """)
                .andExpect(status().isOk());
        assertSaved("新版员工", "operator");
    }

    @Test
    void whenBothSpellingsAreSentTheLaterKeyInTheJsonBodyWins() throws Exception {
        create("""
                {"username":"both_user","password":"Fixture!Pass9","fullName":"正名","realName":"别名",
                 "roleCode":"operator","role":"warehouse_worker"}
                """)
                .andExpect(status().isOk());
        assertSaved("别名", "warehouse_worker");
    }

    @ParameterizedTest
    @ValueSource(strings = {"worker", "warehouse_keeper", "PLATFORM_ADMIN"})
    void unknownLegacyRoleIsRejectedInsteadOfBecomingUnactivated(String role) throws Exception {
        create("""
                {"username":"legacy_user","password":"Fixture!Pass9","realName":"旧版员工","role":"%s"}
                """.formatted(role))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
        verify(users, never()).save(any(User.class));
    }

    @Test
    void legacyRoleAliasGoesThroughTheSameRoleAssignmentGuard() throws Exception {
        create("""
                {"username":"legacy_user","password":"Fixture!Pass9","realName":"旧版员工","role":"factory_super_admin"}
                """)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        verify(users, never()).save(any(User.class));
    }

    private ResultActions create(String body) throws Exception {
        return mvc.perform(post("/api/mobile/F006/users")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, HR)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void assertSaved(String name, String role) {
        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(users).save(saved.capture());
        assertThat(saved.getValue().getFactoryId()).isEqualTo("F006");
        assertThat(saved.getValue().getFullName()).isEqualTo(name);
        assertThat(saved.getValue().getRoleCode()).isEqualTo(role);
    }
}
