package com.cretas.aims.controller;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.scale.ScaleProtocolConfig;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ScaleProtocolConfigRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.simulator.VirtualScaleSimulatorImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * NP-SCALE-1209-R2 (B261 尾项): 虚拟秤模拟器实例必须按工厂隔离。
 *
 * <p>走真实产品入口: MockMvc + 真 {@link JwtAuthInterceptor} (路径 factoryId 必须等于 token 工厂)
 * + 真 {@link PermissionInterceptor} (equipment:read_write) + 真 {@link VirtualScaleSimulatorImpl}。
 * 只有协议仓库是桩。修复前实例表是全进程共享的: F001 的账号在自己的路径下就能列出、查看、
 * 停掉 F006 的模拟器 (JwtAuthInterceptor 只比对路径, 拦不住按实例 ID 的越权)。
 */
class ScaleSimulatorTenantIsolationContractTest {
    private final ObjectMapper json = new ObjectMapper();
    private final UserRepository users = mock(UserRepository.class);
    private final ScaleProtocolConfigRepository protocols = mock(ScaleProtocolConfigRepository.class);
    private final JwtUtil jwt = new JwtUtil();
    private VirtualScaleSimulatorImpl simulator;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-scale-simulator-tenant-contract-20261209");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        JwtAuthInterceptor auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        FactoryRepository factories = mock(FactoryRepository.class);
        when(factories.findById(anyString())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(auth, "factoryRepository", factories);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));

        when(protocols.findById("P-F006")).thenReturn(Optional.of(protocol("P-F006", "F006")));
        when(protocols.findById("P-GLOBAL")).thenReturn(Optional.of(protocol("P-GLOBAL", null)));

        simulator = new VirtualScaleSimulatorImpl(protocols, json);
        mvc = MockMvcBuilders.standaloneSetup(new ScaleSimulatorController(simulator, protocols))
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, json)).build();
    }

    @AfterEach
    void tearDown() {
        simulator.destroy();
    }

    private static ScaleProtocolConfig protocol(String id, String factoryId) {
        ScaleProtocolConfig p = new ScaleProtocolConfig();
        p.setId(id);
        p.setFactoryId(factoryId);
        p.setIsActive(true);
        p.setProtocolName(id);
        // 帧格式必须可用: 否则发数对本厂也失败, 「别厂发数被拒」的断言就成了恒真式 (独立终审 R2 阻断项 2)
        p.setFrameFormat("{\"frameType\":\"ASCII_VARIABLE\",\"fields\":[{\"name\":\"weight\"}]}");
        return p;
    }

    private String token(long id, String factoryId) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(factoryId);
        u.setRoleCode("equipment_admin");
        u.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(u));
        when(users.findByIdAndFactoryId(id, factoryId)).thenReturn(Optional.of(u));
        return "Bearer " + jwt.generateToken(id, factoryId, "scale-contract", "equipment_admin");
    }

    private ResultActions start(String auth, String factoryId, String protocolId) throws Exception {
        String body = "{\"simulatorName\":\"scale\",\"protocolId\":\"" + protocolId + "\"}";
        return mvc.perform(post("/api/mobile/" + factoryId + "/scale-simulator/start")
                .header("Authorization", auth).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode body(ResultActions actions) throws Exception {
        return json.readTree(actions.andReturn().getResponse().getContentAsString());
    }

    @Test
    void anotherFactoryCannotListReadOrStopASimulatorThroughHttp() throws Exception {
        String f006 = token(601L, "F006");
        String f001 = token(101L, "F001");
        JsonNode started = body(start(f006, "F006", "P-F006").andExpect(status().isOk()));
        String id = started.get("simulatorId").asText();
        assertThat(id).isNotBlank();

        JsonNode foreignList = body(mvc.perform(get("/api/mobile/F001/scale-simulator/list").header("Authorization", f001)));
        assertThat(foreignList.get("count").asInt()).as("F001 列表不得出现 F006 的模拟器").isZero();
        JsonNode foreignStats = body(mvc.perform(get("/api/mobile/F001/scale-simulator/stats").header("Authorization", f001)));
        assertThat(foreignStats.get("activeSimulators").asInt()).isZero();
        assertThat(foreignStats.get("simulatorIds").size()).isZero();
        JsonNode foreignStatus = body(mvc.perform(get("/api/mobile/F001/scale-simulator/" + id + "/status").header("Authorization", f001)));
        assertThat(foreignStatus.get("success").asBoolean()).as("F001 不得读取 F006 实例状态").isFalse();
        assertThat(foreignStatus.has("data")).isFalse();
        for (String action : new String[]{"stop", "pause", "resume"}) {
            JsonNode refused = body(mvc.perform(post("/api/mobile/F001/scale-simulator/" + id + "/" + action).header("Authorization", f001)));
            assertThat(refused.get("success").asBoolean()).as("F001 %s F006 实例必须失败", action).isFalse();
        }
        JsonNode send = body(mvc.perform(post("/api/mobile/F001/scale-simulator/" + id + "/send")
                .param("weight", "1.5").header("Authorization", f001)));
        assertThat(send.get("success").asBoolean()).as("F001 不得经 F006 实例发数").isFalse();
        JsonNode stopAll = body(mvc.perform(post("/api/mobile/F001/scale-simulator/stop-all").header("Authorization", f001)));
        assertThat(stopAll.get("stoppedCount").asInt()).isZero();

        JsonNode ownList = body(mvc.perform(get("/api/mobile/F006/scale-simulator/list").header("Authorization", f006)));
        assertThat(ownList.get("count").asInt()).as("F006 自己的实例必须仍在且仍在运行").isEqualTo(1);
        assertThat(ownList.get("data").get(0).get("simulatorId").asText()).isEqualTo(id);
        assertThat(ownList.get("data").get(0).get("status").asText()).isEqualTo("RUNNING");
        JsonNode ownSend = body(mvc.perform(post("/api/mobile/F006/scale-simulator/" + id + "/send")
                .param("weight", "1.5").header("Authorization", f006)));
        assertThat(ownSend.get("success").asBoolean()).as("阳性对照: F006 经自己的实例发数必须成功").isTrue();
        JsonNode ownStatus = body(mvc.perform(get("/api/mobile/F006/scale-simulator/" + id + "/status").header("Authorization", f006)));
        assertThat(ownStatus.get("success").asBoolean()).isTrue();
        JsonNode ownStop = body(mvc.perform(post("/api/mobile/F006/scale-simulator/" + id + "/stop").header("Authorization", f006)));
        assertThat(ownStop.get("success").asBoolean()).isTrue();
        assertThat(body(mvc.perform(get("/api/mobile/F006/scale-simulator/list").header("Authorization", f006)))
                .get("count").asInt()).isZero();
    }

    @Test
    void foreignProtocolRefusedWhileOwnFactoryAndGlobalProtocolsWork() throws Exception {
        String f001 = token(102L, "F001");
        start(f001, "F001", "P-F006").andExpect(status().isNotFound());
        start(f001, "F006", "P-F006").andExpect(status().isForbidden());
        assertThat(body(mvc.perform(get("/api/mobile/F001/scale-simulator/list").header("Authorization", f001)))
                .get("count").asInt()).isZero();
        start(f001, "F001", "P-GLOBAL").andExpect(status().isOk());
        start(token(602L, "F006"), "F006", "P-F006").andExpect(status().isOk());
        assertThat(body(mvc.perform(get("/api/mobile/F001/scale-simulator/list").header("Authorization", f001)))
                .get("count").asInt()).isEqualTo(1);
    }
}
