package com.cretas.aims.service.inventory;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.enums.PurchaseRequisitionStatus;
import com.cretas.aims.entity.inventory.PurchaseRequisition;
import com.cretas.aims.repository.inventory.PurchaseRequisitionRepository;
import com.cretas.aims.service.inventory.impl.PurchaseRequisitionServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import com.cretas.aims.dto.inventory.ConvertPurchaseRequisitionRequest;
import com.cretas.aims.dto.inventory.CreatePurchaseOrderRequest;
import com.cretas.aims.entity.SupplierMaterialPurchaseSpec;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.repository.SupplierMaterialPurchaseSpecRepository;
import com.cretas.aims.service.unit.UnitContractService;
import org.mockito.ArgumentCaptor;
import java.math.BigDecimal;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 请购「我的 + 状态」必须同时生效 (原型缺口 G2): 真实 JPA Context + 真实 Repository. */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class PurchaseRequisitionListFilterRepositoryQueryValidationTest extends TradeJpaQueryTestSupport {

    private static final String F = "IT-PR-FILTER";
    @Autowired private PurchaseRequisitionRepository repo;
    private PurchaseRequisitionServiceImpl service;

    @BeforeEach
    void setUp() {
        repo.deleteAll();
        service = new PurchaseRequisitionServiceImpl(repo, mock(PurchaseService.class),
                mock(com.cretas.aims.repository.UserRepository.class),
                mock(com.cretas.aims.repository.inventory.PurchaseRequisitionApprovalRecordRepository.class),
                mock(com.cretas.aims.repository.SupplierMaterialPurchaseSpecRepository.class),
                mock(com.cretas.aims.service.unit.UnitContractService.class));
        save("A", 1L, PurchaseRequisitionStatus.DRAFT);
        save("B", 1L, PurchaseRequisitionStatus.PENDING_APPROVAL);
        save("C", 2L, PurchaseRequisitionStatus.PENDING_APPROVAL);
        save("D", 2L, PurchaseRequisitionStatus.DRAFT);
        repo.flush();
    }

    private void save(String no, Long requester, PurchaseRequisitionStatus st) {
        PurchaseRequisition pr = new PurchaseRequisition();
        pr.setFactoryId(F);
        pr.setRequisitionNumber("PR-" + no);
        pr.setRequesterId(requester);
        pr.setStatus(st);
        pr.setRequestedItems(List.of(Map.of("materialName", "盐", "quantity", 1, "unit", "kg")));
        repo.save(pr);
    }

    private List<String> numbers(PageResponse<PurchaseRequisition> r) {
        return r.getContent().stream().map(PurchaseRequisition::getRequisitionNumber).sorted().toList();
    }

    @Test
    void mineAndStatusApplyTogether() {
        assertThat(numbers(service.list(F, PurchaseRequisitionStatus.PENDING_APPROVAL, 1L, 1, 20)))
                .containsExactly("PR-B");
        assertThat(numbers(service.list(F, PurchaseRequisitionStatus.PENDING_APPROVAL, 2L, 1, 20)))
                .containsExactly("PR-C");
    }

    @Test
    void singleConditionsStillWork() {
        assertThat(numbers(service.list(F, PurchaseRequisitionStatus.DRAFT, null, 1, 20))).containsExactly("PR-A", "PR-D");
        assertThat(numbers(service.list(F, null, 2L, 1, 20))).containsExactly("PR-C", "PR-D");
        assertThat(numbers(service.list(F, null, null, 1, 20))).hasSize(4);
    }

    @Autowired private SupplierMaterialPurchaseSpecRepository specRepository;
    @Autowired private jakarta.persistence.EntityManager entityManager;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"kg,kg,100,1000", "kg,箱,100,100", "箱,kg,10,1000", "箱,箱,10,100"})
    void approvedPackagePriceUsesItsOwnUnit(String quantityUnit, String priceUnit, String quantity, String expectedPrice) {
        String FACTORY = F;
        String PR_ID = "PG-PR-PACK-1";
        PurchaseService purchaseService = mock(PurchaseService.class);
        UnitContractService unitContractService = mock(UnitContractService.class);
        var service = new PurchaseRequisitionServiceImpl(repo, purchaseService,
                mock(com.cretas.aims.repository.UserRepository.class),
                mock(com.cretas.aims.repository.inventory.PurchaseRequisitionApprovalRecordRepository.class),
                specRepository, unitContractService);
        PurchaseRequisition pr = new PurchaseRequisition();
        pr.setId(PR_ID); pr.setFactoryId(FACTORY); pr.setRequisitionNumber("PG-PR-1");
        pr.setRequesterId(1L); pr.setStatus(PurchaseRequisitionStatus.APPROVED);
        pr.setRequestedItems(List.of(Map.of("materialTypeId", "MAT-1", "materialName", "盐",
                "quantity", new BigDecimal(quantity), "unit", quantityUnit, "unitPrice", new BigDecimal("100"),
                "priceUnit", priceUnit)));
        repo.saveAndFlush(pr);

        SupplierMaterialPurchaseSpec spec = new SupplierMaterialPurchaseSpec();
        spec.setId("PG-SPEC-1"); spec.setFactoryId(FACTORY); spec.setSupplierMaterialId("PG-SM-1");
        spec.setMaterialTypeId("MAT-1"); spec.setName("10kg/箱"); spec.setPurchasePackageUnit("箱");
        spec.setInventoryBaseUnit("kg"); spec.setConversionFactor(new BigDecimal("10"));
        spec.setActive(true); specRepository.saveAndFlush(spec);

        PurchaseOrder po = new PurchaseOrder(); po.setId("PG-PO-1");
        when(unitContractService.areEquivalent(FACTORY, "箱", "箱")).thenReturn(true);
        when(unitContractService.areEquivalent(FACTORY, "kg", "kg")).thenReturn(true);
        when(unitContractService.areEquivalent(FACTORY, "kg", "箱")).thenReturn(false);
        when(purchaseService.createPurchaseOrder(eq(FACTORY), any(), eq(2L))).thenReturn(po);
        ConvertPurchaseRequisitionRequest request = new ConvertPurchaseRequisitionRequest();
        request.setSupplierId("SUP-1");
        ConvertPurchaseRequisitionRequest.LineSelection line = new ConvertPurchaseRequisitionRequest.LineSelection();
        line.setItemIndex(0); line.setMaterialTypeId("MAT-1"); line.setPurchasePackagingSpecId(spec.getId());
        request.setItemSelections(List.of(line));

        // H2 double-encodes JSONB. Exercise the JSON round trip on the PostgreSQL shard.
        boolean postgres = "true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"));
        if (postgres) entityManager.clear();
        service.convertToPO(FACTORY, PR_ID, 2L, request);

        ArgumentCaptor<CreatePurchaseOrderRequest> captured = ArgumentCaptor.forClass(CreatePurchaseOrderRequest.class);
        verify(purchaseService).createPurchaseOrder(eq(FACTORY), captured.capture(), eq(2L));
        CreatePurchaseOrderRequest.PurchaseOrderItemDTO item = captured.getValue().getItems().get(0);
        assertThat(item.getQuantity()).isEqualByComparingTo("10");
        assertThat(item.getUnitPrice()).isEqualByComparingTo(expectedPrice);
        assertThat(item.getUnit()).isEqualTo("箱");
        entityManager.flush();
        assertThat(entityManager.createNativeQuery("select status from purchase_requisitions where id = :id")
                .setParameter("id", PR_ID).getSingleResult().toString()).isEqualTo("CONVERTED_TO_PO");
        if (postgres) entityManager.clear();
        assertThat(repo.findById(PR_ID)).get().extracting(PurchaseRequisition::getStatus)
                .isEqualTo(PurchaseRequisitionStatus.CONVERTED_TO_PO);
    }
}
