package com.cretas.aims.controller;

import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.common.UnifiedDeviceType;
import com.cretas.aims.entity.scale.ScaleProtocolConfig;
import com.cretas.aims.repository.EquipmentRepository;
import com.cretas.aims.repository.ScaleBrandModelRepository;
import com.cretas.aims.repository.ScaleProtocolConfigRepository;
import com.cretas.aims.service.ScaleProtocolAdapterService;
import com.cretas.aims.service.scheduling.SchedulingResourceWriteLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B261 ②: 秤协议入口 (创建/更新/绑定/测试解析) 只能用本厂私有协议或内置公共协议 (factoryId 为空)。
 * 别厂私有协议与不存在的协议得到同一个 404, 且不写库、不解析。
 */
@DisplayName("B261② scale protocol endpoints are factory scoped")
class ScaleDeviceProtocolFactoryScopeTest {

    private static final String BASE = "/api/mobile/F_A/scale-devices";

    private final EquipmentRepository equipment = mock(EquipmentRepository.class);
    private final ScaleProtocolConfigRepository protocols = mock(ScaleProtocolConfigRepository.class);
    private final ScaleBrandModelRepository brands = mock(ScaleBrandModelRepository.class);
    private final ScaleProtocolAdapterService adapter = mock(ScaleProtocolAdapterService.class);
    private MockMvc mvc;

    private static ScaleProtocolConfig protocol(String id, String factoryId) {
        ScaleProtocolConfig p = new ScaleProtocolConfig();
        p.setId(id);
        p.setFactoryId(factoryId);
        return p;
    }

    @BeforeEach
    void setUp() {
        FactoryEquipment scale = new FactoryEquipment();
        scale.setId(1L);
        scale.setFactoryId("F_A");
        scale.setUnifiedDeviceType(UnifiedDeviceType.SCALE);
        when(equipment.findByIdAndFactoryId(1L, "F_A")).thenReturn(Optional.of(scale));
        when(equipment.save(any(FactoryEquipment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(protocols.findById(anyString())).thenReturn(Optional.empty());
        when(protocols.findById("P_A")).thenReturn(Optional.of(protocol("P_A", "F_A")));
        when(protocols.findById("P_B")).thenReturn(Optional.of(protocol("P_B", "F_B")));
        when(protocols.findById("P_G")).thenReturn(Optional.of(protocol("P_G", null)));
        mvc = MockMvcBuilders.standaloneSetup(new ScaleDeviceController(
                equipment, protocols, brands, adapter, mock(SchedulingResourceWriteLock.class))).build();
    }

    private MvcResult bind(String protocolId) throws Exception {
        return mvc.perform(post(BASE + "/1/bind-protocol").contentType(MediaType.APPLICATION_JSON)
                .content("{\"protocolId\":\"" + protocolId + "\"}")).andReturn();
    }

    @Test
    @DisplayName("bind: other factory's private protocol answers exactly like a missing one, nothing saved")
    void bindRejectsOtherFactoryProtocol() throws Exception {
        MvcResult foreign = bind("P_B");
        MvcResult missing = bind("P_X");
        assertEquals(404, foreign.getResponse().getStatus());
        assertEquals(missing.getResponse().getStatus(), foreign.getResponse().getStatus());
        assertEquals(String.valueOf(missing.getResponse().getErrorMessage()),
                String.valueOf(foreign.getResponse().getErrorMessage()));
        verify(equipment, never()).save(any(FactoryEquipment.class));
    }

    @Test
    @DisplayName("negative control: own and builtin protocols still bind")
    void bindAcceptsOwnAndBuiltinProtocol() throws Exception {
        assertEquals(200, bind("P_A").getResponse().getStatus());
        assertEquals(200, bind("P_G").getResponse().getStatus());
    }

    @Test
    @DisplayName("test-parse: other factory's protocol is 404 and never parsed")
    void testParseRejectsOtherFactoryProtocol() throws Exception {
        mvc.perform(post(BASE + "/test-parse").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"protocolId\":\"P_B\",\"rawDataHex\":\"0102\"}"))
                .andExpect(status().isNotFound());
        verify(adapter, never()).dryRunParse(anyString(), anyString());
        verify(adapter, never()).dryRunParse(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("negative control: own protocol test-parse reaches the factory-scoped adapter entry")
    void testParseOwnProtocolUsesScopedAdapter() throws Exception {
        when(adapter.dryRunParse("F_A", "P_A", "0102"))
                .thenReturn(com.cretas.aims.dto.scale.ScaleDataParseResult.error("PARSE_ERROR", "x"));
        mvc.perform(post(BASE + "/test-parse").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"protocolId\":\"P_A\",\"rawDataHex\":\"0102\"}"))
                .andExpect(status().isOk());
        verify(adapter).dryRunParse("F_A", "P_A", "0102");
        verify(adapter, never()).dryRunParse(anyString(), anyString());
    }

    @Test
    @DisplayName("update: other factory's protocol id cannot be written onto own scale")
    void updateRejectsOtherFactoryProtocol() throws Exception {
        mvc.perform(put(BASE + "/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scaleProtocolId\":\"P_B\"}"))
                .andExpect(status().isNotFound());
        verify(equipment, never()).save(any(FactoryEquipment.class));
        mvc.perform(put(BASE + "/1").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scaleProtocolId\":\"P_A\"}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("create: other factory's protocol id is rejected")
    void createRejectsOtherFactoryProtocol() throws Exception {
        mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equipmentCode\":\"S-1\",\"equipmentName\":\"秤\",\"scaleProtocolId\":\"P_B\"}"))
                .andExpect(status().isNotFound());
        verify(equipment, never()).save(any(FactoryEquipment.class));
    }
}
