package com.cretas.aims.controller;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Exact factory-scoped batch-number lookup used by quality scan/manual entry. */
@ExtendWith(MockitoExtension.class)
class ProcessingQualityBatchLookupContractTest {

    @Mock
    private ProductionBatchRepository batchRepository;

    @InjectMocks
    private ProcessingServiceImpl processingService;

    @Test
    void serviceTrimsExactNumberUsesFactoryScopedRepositoryAndDoesNotWrite() {
        ProductionBatch batch = new ProductionBatch();
        batch.setId(10806L);
        batch.setFactoryId("F006");
        batch.setBatchNumber("PB-REAL-10806");
        when(batchRepository.findByFactoryIdAndBatchNumber("F006", "PB-REAL-10806"))
                .thenReturn(Optional.of(batch));

        ProductionBatch result = processingService.getBatchByNumber("F006", "  PB-REAL-10806 ");

        org.junit.jupiter.api.Assertions.assertSame(batch, result);
        verify(batchRepository).findByFactoryIdAndBatchNumber(eq("F006"), eq("PB-REAL-10806"));
    }

    @Test
    void emptyMissingAndForeignFactoryLookupsAreRejectedWithoutWrites() throws Exception {
        BusinessException empty = org.junit.jupiter.api.Assertions.assertThrows(
                BusinessException.class, () -> processingService.getBatchByNumber("F006", "  "));
        org.junit.jupiter.api.Assertions.assertEquals(400, empty.getCode());
        org.mockito.Mockito.verifyNoInteractions(batchRepository);
        when(batchRepository.findByFactoryIdAndBatchNumber("F006", "PB-MISSING"))
                .thenReturn(Optional.empty());
        org.junit.jupiter.api.Assertions.assertThrows(
                ResourceNotFoundException.class, () -> processingService.getBatchByNumber("F006", "PB-MISSING"));
        when(batchRepository.findByFactoryIdAndBatchNumber("F007", "PB-REAL-10806"))
                .thenReturn(Optional.empty());
        org.junit.jupiter.api.Assertions.assertThrows(
                ResourceNotFoundException.class, () -> processingService.getBatchByNumber("F007", "PB-REAL-10806"));

        verify(batchRepository).findByFactoryIdAndBatchNumber("F006", "PB-MISSING");
        verify(batchRepository).findByFactoryIdAndBatchNumber("F007", "PB-REAL-10806");
        verify(batchRepository, never()).save(any(ProductionBatch.class));
    }

    @Test
    void lookupDeclaresQualityPermissionEvenThoughStandaloneMvcOmitsAuthInterceptors() throws Exception {
        RequirePermission permission = ProcessingController.class
                .getMethod("getBatchByNumber", String.class, String.class)
                .getAnnotation(RequirePermission.class);
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                new String[]{"quality:read_write"}, permission.value());
    }

    @Test
    void controllerExposesQualityReadWriteGetLookupWithPersistedIdentity() throws Exception {
        ProcessingService service = org.mockito.Mockito.mock(ProcessingService.class);
        ProductionBatch batch = new ProductionBatch();
        batch.setId(10806L);
        batch.setFactoryId("F006");
        batch.setBatchNumber("PB-REAL-10806");
        when(service.getBatchByNumber("F006", "PB-REAL-10806")).thenReturn(batch);

        ProcessingController controller = new ProcessingController(
                service,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/mobile/F006/processing/batches/lookup")
                        .param("batchNumber", "PB-REAL-10806"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value(10806))
                .andExpect(jsonPath("$.data.factoryId").value("F006"))
                .andExpect(jsonPath("$.data.batchNumber").value("PB-REAL-10806"));
        verify(service).getBatchByNumber("F006", "PB-REAL-10806");
    }

    @Test
    void stagedSubmissionRequiresExistingQualityWritePermission() throws Exception {
        ProcessingService service = mock(ProcessingService.class);
        var permissionService = mock(PermissionService.class);
        var users = mock(UserRepository.class);
        User user = new User();
        user.setId(51L);
        user.setFactoryId("F006");
        user.setRoleCode(FactoryUserRole.quality_inspector.name());
        when(users.findById(51L)).thenReturn(Optional.of(user));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProcessingController(service, null, null, null, null, null, null, null))
                .addInterceptors(new PermissionInterceptor(permissionService, users, new ObjectMapper())).build();
        String path = "/api/mobile/F006/processing/quality/inspections";
        String body = "{\"inspectionStage\":\"INCOMING\",\"inspectionObjectType\":\"MATERIAL_BATCH\",\"inspectionObjectId\":\"raw-1\"}";

        mvc.perform(post(path).requestAttr("userId", 51L).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.meta.module").value("quality"));
        mvc.perform(get(path).requestAttr("userId", 51L).param("stage", "INCOMING"))
                .andExpect(status().isForbidden());
        mvc.perform(get(path).requestAttr("userId", 51L).param("includeStageCounts", "true"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/mobile/F006/processing/quality/inspection-material-batches")
                        .requestAttr("userId", 51L).param("number", "RAW-1"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);

        when(permissionService.hasAnyPermission(user, "quality:read_write")).thenReturn(true);
        when(service.submitInspection(eq("F006"), eq(null), any()))
                .thenReturn(Map.of("inspection", Map.of("id", "saved")));
        mvc.perform(post(path).requestAttr("userId", 51L).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inspection.id").value("saved"));
    }
}
