package com.cretas.aims.ai.tool.impl.scale;

import com.cretas.aims.dto.scale.ProtocolMatchResult;
import com.cretas.aims.dto.scale.ScaleDataParseResult;
import com.cretas.aims.service.ScaleProtocolAdapterService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B261-RETNUM-SCALE-1202 N2: AI 秤工具把调用方工厂传给适配器的「按工厂范围」入口,
 * 不再走不分厂的 dryRunParse / autoDetectProtocolHex (那两条会用到别厂私有协议)。
 * 适配器本身的范围判定由 TwoFactoryResourceIsolationTest#scaleAdapterParsesOnlyOwnOrGlobalProtocols 用真 JPA 守。
 */
@DisplayName("B261 N2 scale AI tools pass the caller factory to the scoped adapter entries")
class ScaleToolProtocolFactoryScopeContractTest {

    private static final String HEX = "2B303031323430206B6720530D0A";

    private final ScaleProtocolAdapterService adapter = mock(ScaleProtocolAdapterService.class);

    @Test
    @DisplayName("test-parse with explicit protocolId parses within the caller factory")
    void testParseUsesFactoryScopedParse() throws Exception {
        ScaleTestParseTool tool = new ScaleTestParseTool();
        ReflectionTestUtils.setField(tool, "scaleProtocolAdapterService", adapter);
        when(adapter.dryRunParse("F_A", "P_B", HEX))
                .thenReturn(ScaleDataParseResult.error("PROTOCOL_NOT_FOUND", "协议不存在: P_B"));
        Map<String, Object> params = new HashMap<>();
        params.put("protocolId", "P_B");
        params.put("testData", HEX);

        tool.doExecute("F_A", params, new HashMap<>());

        verify(adapter).dryRunParse("F_A", "P_B", HEX);
        verify(adapter, never()).dryRunParse(anyString(), anyString());
    }

    @Test
    @DisplayName("test-parse without protocolId auto-detects and parses within the caller factory")
    void testParseAutoDetectUsesFactoryScope() throws Exception {
        ScaleTestParseTool tool = new ScaleTestParseTool();
        ReflectionTestUtils.setField(tool, "scaleProtocolAdapterService", adapter);
        when(adapter.autoDetectProtocolHex("F_A", HEX)).thenReturn(List.of(
                ProtocolMatchResult.builder().protocolId("P_A").confidence(90).build()));
        when(adapter.dryRunParse("F_A", "P_A", HEX))
                .thenReturn(ScaleDataParseResult.error("PARSE_ERROR", "x"));
        Map<String, Object> params = new HashMap<>();
        params.put("testData", HEX);

        tool.doExecute("F_A", params, new HashMap<>());

        verify(adapter).autoDetectProtocolHex("F_A", HEX);
        verify(adapter, never()).autoDetectProtocolHex(HEX);
        verify(adapter).dryRunParse("F_A", "P_A", HEX);
    }

    @Test
    @DisplayName("protocol detect searches only the caller factory's usable protocols")
    void detectUsesFactoryScope() throws Exception {
        ScaleProtocolDetectTool tool = new ScaleProtocolDetectTool();
        ReflectionTestUtils.setField(tool, "scaleProtocolAdapterService", adapter);
        when(adapter.autoDetectProtocolHex("F_A", HEX)).thenReturn(List.of());
        Map<String, Object> params = new HashMap<>();
        params.put("sampleData", HEX);

        tool.doExecute("F_A", params, new HashMap<>());

        verify(adapter).autoDetectProtocolHex("F_A", HEX);
        verify(adapter, never()).autoDetectProtocolHex(HEX);
    }
}
