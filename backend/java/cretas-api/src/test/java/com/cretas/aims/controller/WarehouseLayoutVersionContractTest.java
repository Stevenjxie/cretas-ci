package com.cretas.aims.controller;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.service.platform.FactoryFeatureMenuWriteLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WarehouseLayoutVersionContractTest {
    private static final String PATH = "/api/mobile/F006/warehouse/layout";

    @Test
    void staleSecondEditorCannotReplaceTheFirstEditorsSavedLayout() throws Exception {
        var layouts = mock(FactoryFeatureConfigRepository.class);
        var writeLock = mock(FactoryFeatureMenuWriteLock.class);
        var mapper = new ObjectMapper();
        var existingLayout = new AtomicReference<>(FactoryFeatureConfig.builder()
                .config(Map.of("zones", List.of(), "locations", List.of(), "floors", List.of())).build());
        when(layouts.findByFactoryIdAndModuleIdAndDeletedAtIsNull("F006", "WAREHOUSE_LAYOUT"))
                .thenAnswer(call -> Optional.of(existingLayout.get()));
        when(layouts.save(any(FactoryFeatureConfig.class))).thenAnswer(call -> {
            FactoryFeatureConfig saved = call.getArgument(0);
            existingLayout.set(saved);
            return saved;
        });
        var mvc = MockMvcBuilders.standaloneSetup(new WarehouseLayoutController(layouts,
                        mock(FinishedGoodsBatchRepository.class), new WarehouseLocationCatalog(layouts),
                        mock(PythonLLMClient.class), mapper, writeLock),
                        new FeatureConfigController(layouts, writeLock, null, null, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(0));
        mvc.perform(put(PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"zones\":[{\"id\":\"QA-A\",\"prefix\":\"AA\"}],\"expectedVersion\":0}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.expectedVersion").doesNotExist());
        mvc.perform(put(PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"zones\":[{\"id\":\"QA-B\",\"prefix\":\"BB\"}],\"expectedVersion\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("WAREHOUSE_LAYOUT_VERSION_CONFLICT"))
                .andExpect(jsonPath("$.actionHint").value("请刷新页面，查看最新布局后重新编辑。"));
        mvc.perform(put(PATH).contentType(MediaType.APPLICATION_JSON).content("{\"zones\":[]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/mobile/F006/feature-config/WAREHOUSE_LAYOUT")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"zones\":[]}"))
                .andExpect(status().isForbidden());
        mvc.perform(get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.zones[0].id").value("QA-A"));
        verify(writeLock, times(2)).lock("F006");
        verify(layouts).save(any(FactoryFeatureConfig.class));
    }
}
