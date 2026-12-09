package com.cretas.aims.ai.tool.impl.scale;

import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.enums.DeviceCategory;
import com.cretas.aims.entity.scale.ScaleProtocolConfig;
import com.cretas.aims.entity.scale.ScaleBrandModel;
import com.cretas.aims.ai.client.DashScopeVisionClient;
import com.cretas.aims.util.ScaleBrandMatcher;
import com.cretas.aims.controller.ScaleSimulatorController;
import com.cretas.aims.dto.scale.VirtualScaleConfig;
import com.cretas.aims.service.simulator.VirtualScaleSimulator;
import com.cretas.aims.service.simulator.VirtualScaleSimulatorImpl;
import com.cretas.aims.service.impl.ScaleProtocolAdapterServiceImpl;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.repository.EquipmentRepository;
import com.cretas.aims.repository.ScaleProtocolConfigRepository;
import com.cretas.aims.repository.ScaleBrandModelRepository;
import com.cretas.aims.repository.ScaleProtocolTestCaseRepository;
import com.cretas.aims.service.scheduling.SchedulingResourceWriteLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Map;
import java.util.Optional;
import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScaleDeviceTenantContractTest {
    @Test
    void explicitForeignProtocolMustNotBeBoundButOwnProtocolCanBe() throws Exception {
        var tool = new ScaleAddDeviceTool();
        var equipment = mock(EquipmentRepository.class);
        var protocols = mock(ScaleProtocolConfigRepository.class);
        ReflectionTestUtils.setField(tool, "equipmentRepository", equipment);
        ReflectionTestUtils.setField(tool, "protocolRepository", protocols);
        ReflectionTestUtils.setField(tool, "resourceWriteLock", mock(SchedulingResourceWriteLock.class));
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        var foreign = new ScaleProtocolConfig(); foreign.setId("P"); foreign.setFactoryId("B");
        when(protocols.existsById("P")).thenReturn(true);
        when(protocols.findById("P")).thenReturn(Optional.of(foreign));
        when(equipment.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var params = Map.<String,Object>of("name", "scale", "ip", "127.0.0.1", "port", 123, "protocol", "P");
        assertThatThrownBy(() -> tool.doExecute("A", params, Map.of())).hasMessageContaining("协议");
        verify(equipment, never()).save(any());
        when(protocols.findById("P")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> tool.doExecute("A", params, Map.of())).hasMessage("协议不存在或不可用");
        when(protocols.findById("P")).thenReturn(Optional.of(foreign));
        foreign.setFactoryId("A");
        tool.doExecute("A", params, Map.of());
        verify(equipment).save(argThat(row -> "P".equals(row.getScaleProtocolId())));
    }

    /** 独立终审 R2 阻断项 1: AI 改设备协议只认全局或本厂协议, 别厂私有协议与不存在同样被拒且不保存。 */
    @Test
    void updateDeviceMustNotBindAnotherFactorysPrivateProtocol() throws Exception {
        var tool = new ScaleUpdateDeviceTool();
        var equipment = mock(EquipmentRepository.class);
        var protocols = mock(ScaleProtocolConfigRepository.class);
        ReflectionTestUtils.setField(tool, "equipmentRepository", equipment);
        ReflectionTestUtils.setField(tool, "protocolRepository", protocols);
        ReflectionTestUtils.setField(tool, "resourceWriteLock", mock(SchedulingResourceWriteLock.class));
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        var device = new FactoryEquipment(); device.setId(1L); device.setFactoryId("A");
        device.setDeviceCategory(DeviceCategory.IOT_SCALE); device.setScaleProtocolId("OLD");
        when(equipment.findByIdAndFactoryId(1L, "A")).thenReturn(Optional.of(device));
        when(equipment.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var foreign = new ScaleProtocolConfig(); foreign.setId("P-B"); foreign.setFactoryId("B");
        var global = new ScaleProtocolConfig(); global.setId("P-G"); global.setFactoryId(null);
        var own = new ScaleProtocolConfig(); own.setId("P-A"); own.setFactoryId("A");
        when(protocols.existsById(anyString())).thenReturn(true);
        when(protocols.findById("P-B")).thenReturn(Optional.of(foreign));
        when(protocols.findById("P-G")).thenReturn(Optional.of(global));
        when(protocols.findById("P-A")).thenReturn(Optional.of(own));

        assertThatThrownBy(() -> tool.doExecute("A", Map.of("deviceId", 1L, "protocolId", "P-B"), Map.of()))
                .hasMessage("指定的协议不存在: P-B");
        verify(equipment, never()).save(any());
        assertThat(device.getScaleProtocolId()).isEqualTo("OLD");

        tool.doExecute("A", Map.of("deviceId", 1L, "protocolId", "P-G"), Map.of());
        assertThat(device.getScaleProtocolId()).as("全局协议可绑定").isEqualTo("P-G");
        tool.doExecute("A", Map.of("deviceId", 1L, "protocolId", "P-A"), Map.of());
        assertThat(device.getScaleProtocolId()).as("本厂协议可绑定").isEqualTo("P-A");
        verify(equipment, times(2)).save(any());
    }

    @Test
    void deviceDetailDoesNotRevealForeignProtocol() throws Exception {
        var tool = new ScaleDeviceDetailTool();
        var equipment = mock(EquipmentRepository.class);
        var protocols = mock(ScaleProtocolConfigRepository.class);
        ReflectionTestUtils.setField(tool, "equipmentRepository", equipment);
        ReflectionTestUtils.setField(tool, "protocolRepository", protocols);
        var device = new FactoryEquipment(); device.setId(1L); device.setDeviceCategory(DeviceCategory.IOT_SCALE); device.setScaleProtocolId("P");
        var protocol = new ScaleProtocolConfig(); protocol.setId("P"); protocol.setFactoryId("B");
        when(equipment.findByIdAndFactoryId(1L, "A")).thenReturn(Optional.of(device));
        when(protocols.findById("P")).thenReturn(Optional.of(protocol));
        var foreign = (Map<?, ?>) tool.doExecute("A", Map.of("deviceId", 1L), Map.of()).get("data");
        assertThat(foreign.containsKey("protocol")).isFalse();
        protocol.setFactoryId("A");
        var own = (Map<?, ?>) tool.doExecute("A", Map.of("deviceId", 1L), Map.of()).get("data");
        assertThat(own.containsKey("protocol")).isTrue();
    }

    @Test
    void visionDefaultProtocolMustBelongToFactory() throws Exception {
        var tool = new ScaleAddDeviceVisionTool();
        var equipment = mock(EquipmentRepository.class);
        var protocols = mock(ScaleProtocolConfigRepository.class);
        var vision = mock(DashScopeVisionClient.class);
        var matcher = mock(ScaleBrandMatcher.class);
        ReflectionTestUtils.setField(tool, "equipmentRepository", equipment);
        ReflectionTestUtils.setField(tool, "protocolRepository", protocols);
        ReflectionTestUtils.setField(tool, "resourceWriteLock", mock(SchedulingResourceWriteLock.class));
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "visionClient", vision);
        ReflectionTestUtils.setField(tool, "brandMatcher", matcher);
        when(vision.isAvailable()).thenReturn(true);
        when(vision.parseScaleImage("A", "image", "铭牌")).thenReturn(DashScopeVisionClient.ScaleRecognitionResult.builder().success(true).brand("brand").model("model").build());
        when(matcher.normalizeBrand("brand")).thenReturn(new ScaleBrandMatcher.BrandMatchResult("B", "brand"));
        var model = new ScaleBrandModel(); model.setDefaultProtocolId("P");
        when(matcher.findBrandModel("B", "model")).thenReturn(Optional.of(model));
        var protocol = new ScaleProtocolConfig(); protocol.setId("P"); protocol.setFactoryId("B");
        when(protocols.findById("P")).thenReturn(Optional.of(protocol));
        when(equipment.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var input = Map.<String,Object>of("name", "scale", "cameraConfig", Map.of("imageBase64", "image"));
        tool.doExecute("A", input, Map.of());
        verify(equipment).save(argThat(row -> row.getScaleProtocolId() == null));
        protocol.setFactoryId("A");
        tool.doExecute("A", input, Map.of());
        verify(equipment).save(argThat(row -> "P".equals(row.getScaleProtocolId())));
    }

    @Test
    void explicitOwnProtocolOverridesForeignBrandDefault() throws Exception {
        var tool = new ScaleAddDeviceTool();
        var equipment = mock(EquipmentRepository.class);
        var protocols = mock(ScaleProtocolConfigRepository.class);
        var matcher = mock(ScaleBrandMatcher.class);
        ReflectionTestUtils.setField(tool, "equipmentRepository", equipment);
        ReflectionTestUtils.setField(tool, "protocolRepository", protocols);
        ReflectionTestUtils.setField(tool, "resourceWriteLock", mock(SchedulingResourceWriteLock.class));
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "brandMatcher", matcher);
        var model = new ScaleBrandModel(); model.setDefaultProtocolId("foreign");
        when(matcher.findBrandModel("B", "M")).thenReturn(Optional.of(model));
        var own = new ScaleProtocolConfig(); own.setId("own"); own.setFactoryId("A");
        when(protocols.findById("own")).thenReturn(Optional.of(own));
        when(equipment.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var input = Map.<String,Object>of("name", "scale", "ip", "127.0.0.1", "port", 123, "protocol", "own", "brandCode", "B", "modelCode", "M");
        tool.doExecute("A", input, Map.of());
        verify(equipment).save(argThat(row -> "own".equals(row.getScaleProtocolId())));
        verify(protocols, never()).findById("foreign");
    }

    @Test
    void simulatorRejectsForeignProtocolAcrossEntryPoints() {
        var simulator = mock(VirtualScaleSimulator.class);
        var protocols = mock(ScaleProtocolConfigRepository.class);
        var controller = new ScaleSimulatorController(simulator, protocols);
        var protocol = new ScaleProtocolConfig(); protocol.setId("P"); protocol.setFactoryId("B");
        when(protocols.findById("P")).thenReturn(Optional.of(protocol));
        var config = VirtualScaleConfig.builder().protocolId("P").build();
        assertThatThrownBy(() -> controller.startSimulator("A", config)).hasMessageContaining("404");
        assertThatThrownBy(() -> controller.generateFrame("A", "P", BigDecimal.ONE, "kg", true)).hasMessageContaining("404");
        assertThatThrownBy(() -> controller.generateTestDataset("A", "P", 1, null, null)).hasMessageContaining("404");
        when(protocols.findById("proto-keli-d2008-ascii")).thenReturn(Optional.of(protocol));
        assertThatThrownBy(() -> controller.startKeliD2008("A", "scale")).hasMessageContaining("404");
        verifyNoInteractions(simulator);
        protocol.setFactoryId("A");
        when(simulator.startSimulator("A", "P", config)).thenReturn("S");
        assertThat(controller.startSimulator("A", config).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void platformActorMapsToPlatformPrincipal() {
        assertThat(PrincipalType.fromActor(AuthenticatedActorType.PLATFORM_ADMIN)).isEqualTo(PrincipalType.PLATFORM_USER);
        assertThat(PrincipalType.fromActor(AuthenticatedActorType.FACTORY_USER)).isEqualTo(PrincipalType.FACTORY_USER);
    }

    @Test
    void scopedDryRunRejectsInactiveProtocol() {
        var protocols = mock(ScaleProtocolConfigRepository.class);
        var adapter = new ScaleProtocolAdapterServiceImpl(protocols, mock(ScaleBrandModelRepository.class), mock(ScaleProtocolTestCaseRepository.class), new ObjectMapper());
        var protocol = new ScaleProtocolConfig(); protocol.setId("P"); protocol.setFactoryId("A"); protocol.setIsActive(false);
        when(protocols.findById("P")).thenReturn(Optional.of(protocol));
        assertThat(adapter.dryRunParse("A", "P", "01").getErrorCode()).isEqualTo("PROTOCOL_NOT_FOUND");
        protocol.setIsActive(true);
        assertThat(adapter.dryRunParse("A", "P", "01").getErrorCode()).isEqualTo("INVALID_CONFIG");
    }

    @Test
    void simulatorMustNotReloadAProtocolFromAnotherFactoryAfterControllerCheck() {
        var protocols = mock(ScaleProtocolConfigRepository.class);
        var own = new ScaleProtocolConfig(); own.setId("P"); own.setFactoryId("A"); own.setIsActive(true);
        var foreign = new ScaleProtocolConfig(); foreign.setId("P"); foreign.setFactoryId("B"); foreign.setIsActive(true);
        when(protocols.findById("P")).thenReturn(Optional.of(own), Optional.of(foreign));
        var simulator = new VirtualScaleSimulatorImpl(protocols, new ObjectMapper());
        var controller = new ScaleSimulatorController(simulator, protocols);
        var response = controller.startSimulator("A", VirtualScaleConfig.builder().protocolId("P").build());
        assertThat(response.getBody().get("success")).isEqualTo(false);
        assertThat(simulator.getActiveSimulatorCount("A")).isZero();
    }

    @Test
    void simulatorFrameGenerationReadsProtocolByFactory() {
        var protocols = mock(ScaleProtocolConfigRepository.class);
        var foreign = new ScaleProtocolConfig(); foreign.setId("P"); foreign.setFactoryId("B"); foreign.setIsActive(true);
        foreign.setFrameFormat("{\"frameType\":\"ASCII_VARIABLE\",\"fields\":[{\"name\":\"weight\"}]}");
        when(protocols.findById("P")).thenReturn(Optional.of(foreign));
        var simulator = new VirtualScaleSimulatorImpl(protocols, new ObjectMapper());
        assertThatThrownBy(() -> simulator.generateFrame("A", "P", new BigDecimal("1.5"), "kg", true)).hasMessageContaining("协议不存在");
        assertThatThrownBy(() -> simulator.generateTestDataset("A", "P", 2)).hasMessageContaining("协议不存在");
        assertThatThrownBy(() -> simulator.generateFrame(null, "P", new BigDecimal("1.5"), "kg", true)).hasMessageContaining("工厂ID");
        assertThat(new String(simulator.generateFrame("B", "P", new BigDecimal("1.5"), "kg", true))).isEqualTo("1.5\r\n");
        assertThat(simulator.generateTestDataset("B", "P", 2)).hasSize(2);
        foreign.setFactoryId(null);
        assertThat(simulator.generateTestDataset("A", "P", 3)).as("全局协议照旧可用").hasSize(3);
    }
}
