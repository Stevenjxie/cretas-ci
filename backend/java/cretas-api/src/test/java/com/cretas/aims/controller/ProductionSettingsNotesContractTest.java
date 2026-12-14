package com.cretas.aims.controller;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.dataop.ProductTypeQueryTool;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.SkuAssemblyService;
import com.cretas.aims.service.impl.FactorySettingsServiceImpl;
import com.cretas.aims.service.impl.ProductTypeServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretRecipeGuard;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService.Decision;
import static com.cretas.aims.service.processsecret.ProcessSecretAccessService.Outcome.*;
import static com.cretas.aims.entity.processsecret.ProcessSecretAction.VIEW_FULL;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.cache.annotation.AnnotationCacheOperationSource;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.cache.interceptor.CacheInterceptor;
import com.cretas.aims.service.ProductTypeService;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProductionSettingsNotesContractTest {
    private static final String SETTINGS = "/api/mobile/F/settings/production";
    private static final String PRODUCTS = "/api/mobile/F/product-types";
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final FactorySettingsRepository settings = mock(FactorySettingsRepository.class);
    private final FactorySettings row = FactorySettings.builder().factoryId("F").productionSettings("""
            {"defaultBatchSize":100,"qualityCheckFrequency":"daily","autoApprovalThreshold":90,
             "yieldOverReceiptTolerance":0.3,"auxVarianceThreshold":0.05,"other":{"v":1},
             "qcSampleConsumptionByType":{"INSPECTION":true}}
            """).build();

    private MockMvc settingsApi() {
        when(settings.findByFactoryId("F")).thenReturn(Optional.of(row));
        return MockMvcBuilders.standaloneSetup(new FactorySettingsController(
                new FactorySettingsServiceImpl(settings, json, null), null)).build();
    }

    @Test void oneFieldPreservesSiblingsAndReturnsMergedValues() throws Exception {
        var expected = json.readTree(row.getProductionSettings().replace("100", "120"));
        var result = settingsApi().perform(put(SETTINGS).contentType("application/json")
                .content("{\"defaultBatchSize\":120}")).andExpect(status().isOk()).andReturn();
        verify(settings).save(row);
        assertThat(json.readTree(row.getProductionSettings())).isEqualTo(expected);
        assertThat(json.readTree(result.getResponse().getContentAsString()).at("/data/autoApprovalThreshold").asInt())
                .isEqualTo(90);
    }

    @Test void firstPartialPutRetainsGetDefaults() throws Exception {
        row.setProductionSettings(null);
        var mvc = settingsApi();
        mvc.perform(get(SETTINGS)).andExpect(jsonPath("$.data.autoApprovalThreshold").value(95));
        mvc.perform(put(SETTINGS).contentType("application/json").content("{\"defaultBatchSize\":120}"))
                .andExpect(status().isOk());
        mvc.perform(get(SETTINGS)).andExpect(jsonPath("$.data.autoApprovalThreshold").value(95))
                .andExpect(jsonPath("$.data.defaultBatchSize").value(120));
    }

    @Test void explicitNullClearsScalarButKeepsSamplingPolicy() throws Exception {
        settingsApi().perform(put(SETTINGS).contentType("application/json")
                .content("{\"yieldOverReceiptTolerance\":null,\"qcSampleConsumptionByType\":null}"))
                .andExpect(status().isOk());
        var saved = json.readTree(row.getProductionSettings());
        assertThat(saved.path("yieldOverReceiptTolerance").isNull()).isTrue();
        assertThat(saved.at("/qcSampleConsumptionByType/INSPECTION").asBoolean()).isTrue();
        assertThat(saved.path("defaultBatchSize").asInt()).isEqualTo(100);
    }

    private final ProcessSecretAccessService access = mock(ProcessSecretAccessService.class);
    private final Decision allow = new Decision(ALLOW, null, "owner");
    private final Decision deny = new Decision(DENY, null, "no grant");
    private final ProductTypeRepository products = mock(ProductTypeRepository.class);
    private final ProductTypeServiceImpl service = new ProductTypeServiceImpl(products, json, null, null,
            mock(com.cretas.aims.service.unit.ProductSpecificationConversionSyncService.class));
    private final AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F", "staff");

    private MockMvc productApi() {
        var product = new ProductType();
        product.setId("P");
        product.setFactoryId("F");
        product.setName("Fish");
        product.setUnit("kg");
        when(products.save(any(ProductType.class))).thenAnswer(inv -> inv.getArgument(0));
        product.setNotes("secret-step");
        when(products.findById("P")).thenReturn(Optional.of(product));
        when(products.findVisibleByFactoryId(eq("F"), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(product)));
        when(products.findVisibleByFactoryIdAndIsActiveTrue("F")).thenReturn(List.of(product));
        var assembly = mock(SkuAssemblyService.class);
        when(assembly.getTemplates("F")).thenReturn(List.of(product));
        when(access.audit(eq("F"), eq("P"), eq(actor), eq(VIEW_FULL), anyString(), anyString(), anyString()))
                .thenReturn(true);
        ReflectionTestUtils.setField(service, "processSecretGuard", new ProcessSecretRecipeGuard(null, access));
        // Exercise the real cache annotations across a permission change in the same factory.
        var interceptor = new CacheInterceptor();
        interceptor.setCacheManager(new ConcurrentMapCacheManager());
        interceptor.setCacheOperationSources(new AnnotationCacheOperationSource());
        interceptor.afterPropertiesSet();
        interceptor.afterSingletonsInstantiated();
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(interceptor);
        return MockMvcBuilders.standaloneSetup(new ProductTypeController((ProductTypeService) proxy.getProxy(), null, assembly,
                null, null, null, null)).build();
    }

    @Test void lookupFailureMasksAndPreservesStoredNotes() throws Exception {
        var mvc = productApi();
        when(access.decide(actor, "F", "P", VIEW_FULL)).thenThrow(new IllegalStateException("offline"));
        mvc.perform(put(PRODUCTS + "/P").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .contentType("application/json").content("{\"name\":\"Fillet\",\"unit\":\"kg\",\"notes\":\"blind\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("Fillet"))
                .andExpect(jsonPath("$.data.notes").doesNotExist());
        assertThat(products.findById("P").orElseThrow().getNotes()).isEqualTo("secret-step");
    }

    @Test void hiddenNotesSurviveRoundTripAndBlindEditsButOwnerCanEdit() throws Exception {
        var mvc = productApi();
        var stored = products.findById("P").orElseThrow();
        when(access.decide(actor, "F", "P", VIEW_FULL)).thenReturn(deny);
        for (String suffix : List.of("", ",\"notes\":null", ",\"notes\":\"\"", ",\"notes\":\"replace\"")) {
            mvc.perform(put(PRODUCTS + "/P").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                    .contentType("application/json").content("{\"name\":\"Fillet\",\"unit\":\"kg\"" + suffix + "}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("Fillet"))
                    .andExpect(jsonPath("$.data.notes").doesNotExist())
                    .andExpect(jsonPath("$.data.notesMasked").value(true));
            assertThat(stored.getNotes()).isEqualTo("secret-step");
        }
        when(access.decide(actor, "F", "P", VIEW_FULL)).thenReturn(allow);
        var edit = com.cretas.aims.entity.processsecret.ProcessSecretAction.EDIT;
        when(access.decide(actor, "F", "P", edit)).thenReturn(deny, allow);
        when(access.audit(eq("F"), eq("P"), eq(actor), eq(edit), anyString(), anyString(), anyString()))
                .thenReturn(true);
        for (String expected : List.of("secret-step", "new-step")) {
            mvc.perform(put(PRODUCTS + "/P").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                    .contentType("application/json").content("{\"name\":\"Fillet\",\"unit\":\"kg\",\"notes\":\"new-step\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.notes").value(expected));
            assertThat(stored.getNotes()).isEqualTo(expected);
        }
        verify(access, never()).audit(any(), any(), any(), any(), eq("DENY"), any(), any());
        verify(access).audit(eq("F"), eq("P"), eq(actor), eq(edit), eq("ALLOW"), anyString(), anyString());
        verify(access, times(2)).audit(eq("F"), eq("P"), eq(actor), eq(VIEW_FULL), eq("ALLOW"), anyString(), anyString());
    }

    @Test void detailAndActiveListHonorDecisionAndHideOnError() throws Exception {
        var mvc = productApi();
        // The Web CSV export reads row.notes directly from the paginated list.
        for (String path : List.of("/P", "", "/active")) {
            doReturn(allow, deny).doThrow(new IllegalStateException("policy unavailable"))
                    .when(access).decide(actor, "F", "P", VIEW_FULL);
            doReturn(java.util.Set.of("P"), java.util.Set.of()).doThrow(new IllegalStateException("offline"))
                    .when(access).visibleNoteIds(actor, "F", java.util.Set.of("P"));
            for (boolean allowed : List.of(true, false, false)) {
                String body = mvc.perform(get(PRODUCTS + path).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                assertThat(body).contains("Fish");
                assertThat(body.contains("notesMasked")).isEqualTo(path.equals("/P") && !allowed);
                assertThat(body.contains("secret-step")).as(path).isEqualTo(allowed);
            }
        }
        verify(access).audit(eq("F"), eq("P"), eq(actor), eq(VIEW_FULL), eq("DENY"), anyString(), anyString());
    }

    @Test void failedBatchAuditHidesProtectedNotesOnly() throws Exception {
        var mvc = productApi();
        var policies = mock(com.cretas.aims.repository.processsecret.ProcessSecretPolicyRepository.class);
        var events = mock(com.cretas.aims.repository.processsecret.ProcessSecretAccessEventRepository.class);
        var row = mock(com.cretas.aims.repository.processsecret.ProcessSecretPolicyRepository.NotePolicy.class);
        when(row.getPolicy()).thenReturn(com.cretas.aims.entity.processsecret.ProcessSecretPolicy.builder()
                .factoryId("F").productTypeId("P").ownerUserId(7L)
                .storageMode(com.cretas.aims.entity.processsecret.ProcessSecretStorageMode.CLOUD_RESTRICTED).build());
        when(policies.findNotePolicies(eq("F"), eq(java.util.Set.of("P", "Q")), any(), eq(7L), any()))
                .thenReturn(List.of(row));
        var other = new ProductType();
        other.setFactoryId("F");
        other.setId("Q");
        other.setNotes("ordinary");
        var first = products.findById("P").orElseThrow();
        when(products.findVisibleByFactoryIdAndIsActiveTrue("F")).thenReturn(List.of(first, other));
        var real = new ProcessSecretAccessService(policies, null,
                new com.cretas.aims.service.processsecret.ProcessSecretAuditRecorder(events));
        ReflectionTestUtils.setField(service, "processSecretGuard", new ProcessSecretRecipeGuard(null, real));
        when(events.saveAll(anyList())).thenThrow(new IllegalStateException("audit offline"));
        String body = mvc.perform(get(PRODUCTS + "/active").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("ordinary").doesNotContain("secret-step");
        verify(events).saveAll(anyList());
    }

    @Test void unidentifiedCallerCannotSeeNotes() throws Exception {
        String body = productApi().perform(get(PRODUCTS + "/P")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("Fish").doesNotContain("secret-step");
    }

    @Test void templateEntityCannotBypassProjection() throws Exception {
        String body = productApi().perform(get(PRODUCTS + "/templates")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("Fish").doesNotContain("secret-step");
    }

    @Test void updateToolCannotOverwriteHiddenNotesViaDescription() throws Exception {
        productApi();
        var stored = products.findById("P").orElseThrow();
        when(products.findByIdAndFactoryId("P", "F")).thenReturn(Optional.of(stored));
        var tool = new com.cretas.aims.ai.tool.impl.dataop.ProductUpdateTool();
        ReflectionTestUtils.setField(tool, "productTypeRepository", products);
        ReflectionTestUtils.setField(tool, "processSecretGuard", new ProcessSecretRecipeGuard(null, access));
        when(access.decide(actor, "F", "P", VIEW_FULL)).thenThrow(new IllegalStateException("offline")).thenReturn(deny, allow);
        var edit = com.cretas.aims.entity.processsecret.ProcessSecretAction.EDIT;
        when(access.decide(actor, "F", "P", edit)).thenReturn(allow);
        when(access.audit(eq("F"), eq("P"), eq(actor), eq(edit), anyString(), anyString(), anyString()))
                .thenReturn(true);
        ReflectionTestUtils.setField(tool, "objectMapper", json);
        var call = ToolCall.of("2", tool.getToolName(),
                "{\"productTypeId\":\"P\",\"productName\":\"Fillet\",\"description\":\"blind\"}");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            tool.execute(call, Map.of("factoryId", "F", "userId", 7L));
            assertThat(stored.getNotes()).isEqualTo("secret-step");
            tool.execute(call, Map.of("factoryId", "F", "userId", 7L));
            assertThat(stored.getName()).isEqualTo("Fillet");
            assertThat(stored.getNotes()).isEqualTo("secret-step");
            tool.execute(call, Map.of("factoryId", "F", "userId", 7L));
            assertThat(stored.getNotes()).isEqualTo("blind");
        }
    }

    @Test void queryToolHonorsDecision() throws Exception {
        productApi();
        var tool = new ProductTypeQueryTool();
        ReflectionTestUtils.setField(tool, "productTypeService", service);
        ReflectionTestUtils.setField(tool, "objectMapper", json);
        when(access.visibleNoteIds(actor, "F", java.util.Set.of("P")))
                .thenReturn(java.util.Set.of("P"), java.util.Set.of());
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            for (boolean allowed : List.of(true, false)) {
                String body = tool.execute(ToolCall.of("1", tool.getToolName(), "{}"),
                        Map.of("factoryId", "F", "userId", 7L));
                assertThat(body).contains("Fish");
                assertThat(body.contains("secret-step")).isEqualTo(allowed);
            }
        }
    }
}
