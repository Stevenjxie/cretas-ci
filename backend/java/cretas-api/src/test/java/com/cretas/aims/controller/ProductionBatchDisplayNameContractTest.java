package com.cretas.aims.controller;

import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class ProductionBatchDisplayNameContractTest {
    private static final String FACTORY = "F006";
    private static final String ANCHOR = "__RAW_WORKFLOW_OWNER__RMT-F006";
    private static final String LIST_URL = "/api/mobile/F006/processing/";

    @Mock private ProductionBatchRepository batches;
    @Mock private ProductTypeRepository products;
    @Mock private RawMaterialTypeRepository materials;
    @InjectMocks private ProcessingServiceImpl processingService;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(
                new ProcessingController(processingService, null, null, null, null, null, null, null)
        ).build();
    }

    @Test
    void weighingListResolvesStoredAndLegacyAnchorsWithoutReplacingOrdinaryProductNames() throws Exception {
        ProductionBatch anchor = batch(1L, "RMT-F006", ANCHOR);
        ProductionBatch ordinary = batch(2L, "PT-F006", "盐水牛腱");
        ProductionBatch legacy = batch(3L, "RMT-F006", null);
        ProductionBatch missing = batch(4L, "RMT-MISSING", "__RAW_WORKFLOW_OWNER__RMT-MISSING");
        RawMaterialType raw = new RawMaterialType();
        raw.setName("鲜牛腱");
        ProductType owner = new ProductType();
        owner.setName(ANCHOR);
        when(materials.findByIdAndFactoryId("RMT-F006", FACTORY)).thenReturn(Optional.of(raw));
        when(products.findByIdAndFactoryId("RMT-F006", FACTORY)).thenReturn(Optional.of(owner));
        when(batches.findByFactoryIdAndStatusIncludingClerkWip(
                eq(FACTORY), eq(ProductionBatchStatus.IN_PROGRESS), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(anchor, ordinary, legacy, missing)));

        mvc.perform(get(LIST_URL + "batches-with-clerk-wip").param("status", "IN_PROGRESS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(4))
                .andExpect(jsonPath("$.data.content[0].productTypeId").value("RMT-F006"))
                .andExpect(jsonPath("$.data.content[0].productName").value("鲜牛腱"))
                .andExpect(jsonPath("$.data.content[0].productType").value("鲜牛腱"))
                .andExpect(jsonPath("$.data.content[1].productName").value("盐水牛腱"))
                .andExpect(jsonPath("$.data.content[2].productName").value("鲜牛腱"))
                .andExpect(jsonPath("$.data.content[3].productName").doesNotExist());

        assertEquals(ANCHOR, anchor.getProductName());
        assertNull(legacy.getProductName());
        verifyNoMoreInteractions(products);
    }

    @Test
    void mobileBatchListUsesTheSameDisplayName() throws Exception {
        RawMaterialType raw = new RawMaterialType();
        raw.setName("鲜牛腱");
        when(materials.findByIdAndFactoryId("RMT-F006", FACTORY)).thenReturn(Optional.of(raw));
        when(batches.findByFactoryIdAndStatus(
                eq(FACTORY), eq(ProductionBatchStatus.IN_PROGRESS), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(batch(1L, "RMT-F006", ANCHOR))));

        mvc.perform(get(LIST_URL + "batches").param("status", "IN_PROGRESS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].productName").value("鲜牛腱"));
    }

    private ProductionBatch batch(long id, String productTypeId, String name) {
        ProductionBatch batch = new ProductionBatch();
        batch.setId(id);
        batch.setFactoryId(FACTORY);
        batch.setProductTypeId(productTypeId);
        batch.setProductName(name);
        batch.setBatchNumber("PB-" + id);
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        return batch;
    }
}
