package com.cretas.aims.ai.tool.impl.user;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.dto.user.CreateUserRequest;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.service.UserService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserCreateToolContractTest {
    @Mock
    private UserService userService;

    @InjectMocks
    private UserCreateTool tool;

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {false, true})
    void reportsActivationFromTheCreatedAccountWithoutExposingThePassword(Boolean isActive) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        UserDTO created = new UserDTO();
        created.setId(12L);
        created.setUsername("test_operator");
        created.setFullName("测试用户");
        created.setIsActive(isActive);
        when(userService.createUser(eq("F-TEST"), any(CreateUserRequest.class))).thenReturn(created);

        String password = "Example!Pass9";
        ToolCall call = ToolCall.of("create-1", "user_create", mapper.writeValueAsString(Map.of(
                "username", "test_operator", "fullName", "测试用户", "password", password)));
        String response = tool.execute(call, Map.of("factoryId", "F-TEST", "userId", 10L));

        JsonNode result = mapper.readTree(response);
        assertThat(result.path("success").asBoolean()).isTrue();
        JsonNode data = result.path("data");
        assertThat(data.path("userId").asLong()).isEqualTo(12L);
        String message = "用户 测试用户 创建成功，用户名: test_operator";
        assertThat(data.path("message").asText()).isEqualTo(Boolean.TRUE.equals(isActive)
                ? message : message + "。账号尚未启用，请到账号管理启用后登录");
        assertThat(response).doesNotContain(password);

        ArgumentCaptor<CreateUserRequest> request = ArgumentCaptor.forClass(CreateUserRequest.class);
        verify(userService).createUser(eq("F-TEST"), request.capture());
        assertThat(request.getValue().getIsActive()).isNull();
    }
}
