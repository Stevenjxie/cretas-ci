package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy.RehydratedPrincipal;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry.ResolvedTool;
import com.cretas.aims.ai.tool.impl.smartbi.FactoryChartAnalysisTool;
import com.cretas.aims.ai.tool.impl.smartbi.FactoryChartAnalysisFailureRelay;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.client.PythonServiceCircuitBreaker;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.controller.FactoryChartAnalysisController;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.config.FactoryToolConfigRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.ConnectException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real runtime descriptor + ToolRuntimeRegistry + DefaultToolExecutionGateway contract. */
@ExtendWith(MockitoExtension.class)
class FactoryChartAnalysisGatewayContractTest {

    @Mock ToolPrincipalPolicy principalPolicy;
    @Mock ToolRegistry toolRegistry;
    @Mock FactoryToolConfigRepository factoryToolConfigRepository;
    @Mock ToolExecutionLedgerService ledgerService;
    @Mock PythonSmartBIClient pythonClient;
    @Mock FactoryChartAnalysisFailureRelay failureRelay;

    DefaultToolExecutionGateway gateway;
    FactoryChartAnalysisTool tool;
    RehydratedPrincipal current;

    @BeforeEach
    void setUp() throws Exception {
        tool = new FactoryChartAnalysisTool(pythonClient, failureRelay);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        lenient().when(toolRegistry.getExecutor("smartbi_factory_analysis"))
                .thenReturn(Optional.of(tool));
        lenient().when(factoryToolConfigRepository.findByFactoryIdAndToolName(any(), any()))
                .thenReturn(Optional.empty());
        current = new RehydratedPrincipal(
                new ExecutionPrincipal("F006", "FACTORY", "42", PrincipalType.FACTORY_USER,
                        Set.of("factory_super_admin"), Set.of("analytics:read"), Set.of()),
                Map.of("factoryId", "F006", "tenantId", "F006", "businessType", "FACTORY",
                        "userId", 42L, "userRole", "factory_super_admin"));
        lenient().when(principalPolicy.rehydrate(any())).thenReturn(Optional.of(current));
        lenient().when(ledgerService.beginAudit(any(), any())).thenReturn("audit-factory-analysis");
        ToolRuntimeRegistry runtime = new ToolRuntimeRegistry(
                toolRegistry, factoryToolConfigRepository,
                com.cretas.aims.ai.tool.gateway.descriptor.RuntimeToolDescriptorRegistry.loadDefault());
        gateway = new DefaultToolExecutionGateway(
                principalPolicy, runtime, mock(ToolConfirmationLease.class), ledgerService,
                new ObjectMapper());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pointFocusRequests")
    void selectedPointReachesPythonOverHttp(String scenario, String question, String focusJson) throws Exception {
        var mapper = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("{\"success\":true,\"data\":{\"status\":\"answered\"}}"));
            var config = new PythonSmartBIConfig();
            config.setEnabled(true);
            config.setUrl(server.url("/").newBuilder().host("127.0.0.1").build().toString());
            var client = new PythonSmartBIClient(config, new OkHttpClient(), new ObjectMapper(),
                    new PythonServiceCircuitBreaker(), "test-secret");
            var relay = new FactoryChartAnalysisFailureRelay();
            var realTool = new FactoryChartAnalysisTool(client, relay);
            ReflectionTestUtils.setField(realTool, "objectMapper", new ObjectMapper());
            lenient().when(toolRegistry.getExecutor("smartbi_factory_analysis")).thenReturn(Optional.of(realTool));

            var expectedFocus = mapper.readTree(focusJson);
            var body = mapper.createObjectNode().put("question", question).put("source", "business");
            body.set("pointFocus", expectedFocus);
            mockMvc(relay).perform(factoryAnalysisPost(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("answered"));

            var outgoing = server.takeRequest(2, TimeUnit.SECONDS);
            assertThat(outgoing).isNotNull();
            assertThat(outgoing.getPath()).isEqualTo("/api/smartbi/financial-dashboard/factory-analysis");
            assertThat(outgoing.getHeader("X-Factory-Id")).isEqualTo("F006");
            var actual = mapper.readTree(outgoing.getBody().readUtf8());
            assertThat(actual).isEqualTo(body);
        }
    }


    private static Stream<Arguments> correlationHeaders() {
        return Stream.of(Arguments.of("corr-fa-42", false), Arguments.of("", true),
                Arguments.of("x".repeat(65), true), Arguments.of("bad\r\nvalue", true));
    }

    @ParameterizedTest
    @MethodSource("correlationHeaders")
    void correlatesPythonClarification(String correlation, boolean internal) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(FactoryChartAnalysisController.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override
            protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                // Snapshot lazy MDC before the controller restores the caller's userId.
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        String previousUser = org.slf4j.MDC.get("userId");
        events.start();
        logger.addAppender(events);
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("{\"success\":true,\"data\":{\"status\":\"clarification\",\"reasonCode\":\"FA_SUBJECT_UNKNOWN\"}}"));
            var config = new PythonSmartBIConfig();
            config.setEnabled(true);
            config.setUrl(server.url("/").newBuilder().host("127.0.0.1").build().toString());
            var client = new PythonSmartBIClient(config, new OkHttpClient(), new ObjectMapper(),
                    new PythonServiceCircuitBreaker(), "test-secret");
            var relay = new FactoryChartAnalysisFailureRelay();
            var realTool = new FactoryChartAnalysisTool(client, relay);
            ReflectionTestUtils.setField(realTool, "objectMapper", new ObjectMapper());
            lenient().when(toolRegistry.getExecutor("smartbi_factory_analysis")).thenReturn(Optional.of(realTool));

            var body = new ObjectMapper().createObjectNode().put("question", "private-question").put("source", "business");
            var post = factoryAnalysisPost(body);
            if (!correlation.isEmpty()) post.header("X-Correlation-ID", correlation);
            org.slf4j.MDC.put("userId", "private-user");
            mockMvc(relay).perform(post).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.reasonCode").value("FA_SUBJECT_UNKNOWN"));
            assertThat(org.slf4j.MDC.get("userId")).isEqualTo("private-user");
            var outgoing = server.takeRequest(2, TimeUnit.SECONDS);
            assertThat(outgoing).isNotNull();
            String trace = outgoing.getHeader("X-Correlation-ID");
            assertThat(outgoing.getHeaders().values("X-Correlation-ID")).containsExactly(trace);
            if (internal) {
                assertThat(trace).matches("factory-analysis-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}-trace");
            } else {
                assertThat(trace).isEqualTo(correlation);
            }
            assertThat(events.list).singleElement().satisfies(event -> {
                assertThat(event.getMDCPropertyMap()).containsEntry("correlationId", trace)
                        .doesNotContainKey("userId").doesNotContainValue("private-user");
                assertThat(event.getFormattedMessage()).isEqualTo(
                        "smartbi_factory_analysis finish factoryId=F006 traceId=" + trace + " reasonCode=FA_SUBJECT_UNKNOWN")
                        .doesNotContain("private-question", "private-user");
                if (internal && !correlation.isEmpty()) {
                    assertThat(outgoing.getHeaders().toString()).doesNotContain(correlation);
                    assertThat(event.getFormattedMessage()).doesNotContain(correlation);
                }
            });
        } finally {
            if (previousUser == null) org.slf4j.MDC.remove("userId");
            else org.slf4j.MDC.put("userId", previousUser);
            logger.detachAppender(events);
            events.stop();
        }
    }

    private static Stream<Arguments> pointFocusRequests() {
        return Stream.of(
                Arguments.of("成品入库良品", "只看「成品入库良品」在 2026-10-28 这一点（2,682.13 KG）：这个数是怎么来的？和其他日期相比是否异常？可能原因是什么？\n"
                                + "该点原始行：日期=2026-10-28，产品=牛肉丝/片缓化料 · BCP2026100003，工序=成品入库，合格数=2,682.13 KG，不良数=0 KG",
                        """
                        {"metric":"good","date":"2026-10-28","process":"成品入库","unit":"KG","value":2682.13,
                         "comparisonStart":"2026-10-01","comparisonEnd":"2026-11-30"}
                        """),
                Arguments.of("砍排修油报工不良率", "只看「砍排修油报工不良率（盒）」在 2026-11-08 这一点（11.8 %）：这个数是怎么来的？和其他日期相比是否异常？可能原因是什么？\n"
                                + "该点原始行：日期=2026-11-08，产品=嫩滑牛肉片 · CP202610120011，工序=砍排修油，合格数=2,055.79 盒，不良数=275 盒",
                        """
                        {"metric":"defect_rate","date":"2026-11-08","process":"砍排修油","unit":"盒","value":11.798574732172353,
                         "comparisonStart":"2026-10-01","comparisonEnd":"2026-11-30"}
                        """),
                Arguments.of("24 位十进制和无对照期间", "查看良品点", """
                        {"metric":"good","date":"2026-10-28","process":"成品入库","unit":"KG",
                         "value":12345678901234567890.1234}
                        """));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/pointFocus/factoryId=\"F007\"", "/pointFocus/dateRangeValid=true", "/pointFocus/metric=\"unknown\"",
            "/pointFocus/metric=0", "/contextId=\"ctx-1\"", "/pointFocusSelectionValid=true",
            "/source=\"upload\"", "/source=null", "/uploadId=101", "/analysisSubject=\"专题\"", "/factoryId=\"F007\"",
            "/pointFocus/date=\"1999-10-28\"", "/pointFocus/date=\"2101-10-28\"",
            "/pointFocus/date=\"2026-02-30\"", "/pointFocus/date=[2026,10,28]", "/pointFocus/comparisonStart=null",
            "/pointFocus/comparisonStart=\"2026-10-29\"", "/pointFocus/comparisonEnd=\"2027-10-02\"",
            "/pointFocus/process=\"\"", "/pointFocus/unit=\"\"", "/pointFocus/value=1e24", "/pointFocus/value=1e-25"
    })
    void rejectsInvalidPointFocusAtHttpEdge(String edit) throws Exception {
        var mapper = new ObjectMapper();
        var body = (ObjectNode) mapper.readTree("""
                {"question":"查看良品点","source":"business","pointFocus":
                 {"metric":"good","date":"2026-10-28","process":"成品入库","unit":"KG","value":2682.13,
                  "comparisonStart":"2026-10-01","comparisonEnd":"2026-11-30"}}
                """);
        int equals = edit.indexOf('=');
        int lastSlash = edit.lastIndexOf('/', equals);
        var parent = (ObjectNode) body.at(edit.substring(0, lastSlash));
        parent.set(edit.substring(lastSlash + 1, equals), mapper.readTree(edit.substring(equals + 1)));

        mockMvc(failureRelay).perform(factoryAnalysisPost(body)).andExpect(status().isBadRequest());
        verifyNoInteractions(principalPolicy, pythonClient);
    }

    private MockMvc mockMvc(FactoryChartAnalysisFailureRelay relay) {
        var principalFactory = mock(AuthenticatedToolPrincipalFactory.class);
        lenient().when(principalFactory.create(PrincipalType.FACTORY_USER, "F006", 42L, "factory_super_admin"))
                .thenReturn(current.principal());
        var mapper = new ObjectMapper().findAndRegisterModules();
        return MockMvcBuilders.standaloneSetup(new FactoryChartAnalysisController(gateway, principalFactory, mapper, relay))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static MockHttpServletRequestBuilder factoryAnalysisPost(ObjectNode body) {
        return post("/api/mobile/F006/smart-bi/factory-analysis")
                .requestAttr("factoryId", "F006").requestAttr("userId", 42L)
                .requestAttr("role", "factory_super_admin")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(
                        AuthenticatedActorType.FACTORY_USER, 42L, "F006", "factory_super_admin"))
                .contentType("application/json").content(body.toString());
    }

    @Test
    void nodeControllerReturnsOld400WhenPythonConnectionIsRefused() throws Exception {
        var config = new PythonSmartBIConfig();
        config.setEnabled(true);
        config.setUrl("http://127.0.0.1:9");
        var breaker = new PythonServiceCircuitBreaker();
        var mapper = new ObjectMapper();
        var transport = new OkHttpClient.Builder()
                .addInterceptor(chain -> {
                    assertThat(chain.request().url().toString()).isEqualTo(
                            "http://127.0.0.1:9/api/smartbi/financial-dashboard/factory-analysis");
                    throw new ConnectException("sandbox Python connection refused");
                }).build();
        var client = new PythonSmartBIClient(config, transport, mapper, breaker, "test-secret");
        var relay = new FactoryChartAnalysisFailureRelay();
        var realTool = new FactoryChartAnalysisTool(client, relay);
        ReflectionTestUtils.setField(realTool, "objectMapper", mapper);
        when(toolRegistry.getExecutor("smartbi_factory_analysis")).thenReturn(Optional.of(realTool));
        var principalFactory = mock(AuthenticatedToolPrincipalFactory.class);
        when(principalFactory.create(PrincipalType.FACTORY_USER, "F006", 42L, "factory_super_admin")).thenReturn(current.principal());
        var controller = new FactoryChartAnalysisController(gateway, principalFactory, mapper, relay);

        MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build()
                .perform(post("/api/mobile/F006/smart-bi/factory-analysis")
                        .requestAttr("factoryId", "F006").requestAttr("userId", 42L)
                        .requestAttr("role", "factory_super_admin")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(
                                AuthenticatedActorType.FACTORY_USER, 42L, "F006", "factory_super_admin"))
                        .contentType("application/json").content("{\"question\":\"本厂产量趋势\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Tool execution failed"));
        verify(ledgerService).completeAudit("audit-factory-analysis", ToolExecutionStatus.FAILED,
                GatewayResultCode.TOOL_EXECUTION_FAILED);
        assertThat(breaker.getMetrics().get("totalFailures")).isEqualTo(1L);
    }

    @Test
    void approvedFactoryPrincipalReachesRealGatewayAndPythonWithFixedPermit() throws Exception {
        when(pythonClient.callFactoryChartAnalysis(
                eq("F006"), eq("42"), eq("factory_super_admin"), any(), any()))
                .thenReturn(Map.of("success", true, "data", Map.of("factoryId", "F006")));

        ToolExecutionResult result = gateway.execute(command("F006", "42"));

        assertThat(result.status()).isEqualTo(ToolExecutionStatus.SUCCEEDED);
        verify(pythonClient).callFactoryChartAnalysis(
                eq("F006"), eq("42"), eq("factory_super_admin"), any(),
                argThat(body -> "本厂产量趋势".equals(body.get("question"))
                        && !body.containsKey("factory_id")));
    }

    @Test
    void explicitUploadedJointSelectionReachesPythonWithAllThreeIds() throws Exception {
        when(pythonClient.callFactoryChartAnalysis(
                eq("F006"), eq("42"), eq("factory_super_admin"), any(), any()))
                .thenReturn(Map.of("success", true, "data", Map.of("factoryId", "F006")));
        ToolExecutionResult result = gateway.execute(commandWithUploads("F006", "42"));
        assertThat(result.status()).isEqualTo(ToolExecutionStatus.SUCCEEDED);
        verify(pythonClient).callFactoryChartAnalysis(eq("F006"), eq("42"), eq("factory_super_admin"), any(),
                argThat(body -> "upload".equals(body.get("source"))
                        && Integer.valueOf(101).equals(body.get("upload_id"))
                        && Integer.valueOf(202).equals(body.get("inspection_upload_id"))
                        && Integer.valueOf(303).equals(body.get("cost_upload_id"))));
    }

    @Test
    void crossFactoryOrRevokedPrincipalCannotReachPython() throws Exception {
        when(principalPolicy.rehydrate(any())).thenReturn(Optional.empty());

        assertThat(gateway.execute(command("F007", "42")).status())
                .isEqualTo(ToolExecutionStatus.DENIED);
        assertThat(gateway.execute(command("F006", "99")).status())
                .isEqualTo(ToolExecutionStatus.DENIED);
        verifyNoInteractions(pythonClient);
    }

    @Test
    void maliciousBodyActorAndRestaurantBusinessTypeCannotReachPython() throws Exception {
        ToolExecutionCommand malicious = command("F006", "42");
        malicious = new ToolExecutionCommand(
                malicious.requestId(), malicious.correlationId(), malicious.traceId(),
                malicious.toolName(), malicious.expectedDescriptorVersion(),
                new ObjectMapper().createObjectNode().put("question", "本厂产量趋势")
                        .put("userId", "9999").put("factoryId", "F007"),
                malicious.principal(), malicious.source(), malicious.mode(),
                malicious.idempotencyKey(), malicious.confirmationProof(), malicious.approvalProof(),
                malicious.deadline());
        assertThat(gateway.execute(malicious).status()).isEqualTo(ToolExecutionStatus.FAILED);
        verifyNoInteractions(pythonClient);

        RehydratedPrincipal restaurant = new RehydratedPrincipal(
                new ExecutionPrincipal("R001", FactoryType.RESTAURANT.name(), "42", PrincipalType.FACTORY_USER,
                        Set.of("restaurant_manager"), Set.of("analytics:read"), Set.of()),
                Map.of("factoryId", "R001", "businessType", "RESTAURANT", "userId", 42L));
        when(principalPolicy.rehydrate(any())).thenReturn(Optional.of(restaurant));
        assertThat(gateway.execute(command("R001", "42")).status())
                .isEqualTo(ToolExecutionStatus.DENIED);
        verifyNoInteractions(pythonClient);
    }

    private ToolExecutionCommand command(String factoryId, String userId) {
        return new ToolExecutionCommand(
                "factory-analysis-test-" + factoryId + "-" + userId,
                "corr-factory-analysis", "trace-factory-analysis", "smartbi_factory_analysis",
                "1.0.0", new ObjectMapper().createObjectNode().put("question", "本厂产量趋势"),
                new ExecutionPrincipal(factoryId, "FACTORY", userId, PrincipalType.FACTORY_USER,
                        Set.of("factory_super_admin"), Set.of("analytics:read"), Set.of()),
                ToolExecutionSource.HTTP_CONTROLLER, ToolExecutionMode.EXECUTE,
                Optional.empty(), Optional.empty(), Optional.empty(), Instant.now().plusSeconds(90));
    }

    private ToolExecutionCommand commandWithUploads(String factoryId, String userId) {
        ToolExecutionCommand base = command(factoryId, userId);
        return new ToolExecutionCommand(base.requestId() + "-uploads", base.correlationId(), base.traceId(),
                base.toolName(), base.expectedDescriptorVersion(),
                new ObjectMapper().createObjectNode().put("question", "联合分析")
                        .put("source", "upload").put("uploadId", 101)
                        .put("inspectionUploadId", 202).put("costUploadId", 303),
                base.principal(), base.source(), base.mode(), base.idempotencyKey(), base.confirmationProof(),
                base.approvalProof(), base.deadline());
    }
}
