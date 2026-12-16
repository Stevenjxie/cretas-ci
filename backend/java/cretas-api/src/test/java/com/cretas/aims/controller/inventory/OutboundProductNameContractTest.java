package com.cretas.aims.controller.inventory;

import com.cretas.aims.controller.warehouse.WarehouseDeliveryController;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.sales.impl.SalesDeliveryBatchAllocationServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OutboundProductNameContractTest {
    private static final String ID = "59174db1-f1f9-406c-9bdd-25ac837288aa";
    private final SalesService sales = mock(SalesService.class);
    private final ProductTypeRepository products = mock(ProductTypeRepository.class);
    private final SalesDeliveryRecord record = new SalesDeliveryRecord();
    private final SalesDeliveryItem item = new SalesDeliveryItem();
    private final ProductType product = new ProductType();

    @BeforeEach void setUp() {
        product.setId(ID);
        product.setFactoryId("F006");
        product.setName("牛肉丸");
        record.setFactoryId("F006");
        record.setDeliveryNumber("DLV-1");
        record.setItems(List.of(item));
        item.setId(1L);
        item.setDeliveryRecord(record);
        item.setDeliveredQuantity(BigDecimal.valueOf(2));
        item.setUnit("kg");
        item.setProductTypeId(ID);
        when(products.findByFactoryIdAndIdIn("F006", Set.of(ID))).thenReturn(List.of(product));
    }

    @Test void confirmDialogGetsNameFromSalesDetailWithoutChangingSource() {
        when(sales.getDeliveryRecordById("F006", "d1")).thenReturn(record);
        var controller = new SalesController(sales, null, null, null, null, null,
                products, null, null, null, null, null);
        var line = controller.getDelivery("F006", "d1").getData().getItems().get(0);
        assertThat(line.getProductName()).isEqualTo("牛肉丸");
        assertThat(line.getProductTypeId()).isEqualTo(ID);
        assertThat(line.getProductType()).isNull();
        assertThat(item.getProductName()).isNull();
    }

    @Test void warehouseHistoryAndPendingUseOneLookupPerPageAndPreserveSnapshots() {
        var snapshot = new SalesDeliveryItem();
        snapshot.setProductTypeId(ID);
        snapshot.setProductName("原品名");
        record.setItems(List.of(item, snapshot));
        var page = PageResponse.of(List.of(record), 1, 20, 1L);
        when(sales.getWarehouseDeliveryHistory("F006", 1, 20)).thenReturn(page);
        when(sales.getPendingWarehouseDeliveries("F006", 1, 20)).thenReturn(page);
        var controller = new WarehouseDeliveryController(sales, null);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("productTypeRepository", products);
        var injection = new AutowiredAnnotationBeanPostProcessor();
        injection.setBeanFactory(beans);
        injection.processInjection(controller);
        for (var result : List.of(controller.listHistory("F006", 1, 20), controller.listPending("F006", 1, 20))) {
            assertThat(result.getData().getContent().get(0).getItems())
                    .extracting(SalesDeliveryItem::getProductName).containsExactly("牛肉丸", "原品名");
        }
        verify(products, times(2)).findByFactoryIdAndIdIn("F006", Set.of(ID));
        assertThat(item.getProductName()).isNull();
    }

    @Test void fifoRefusalNamesProductAndKeepsShortfall() {
        when(products.findById(ID)).thenReturn(Optional.of(product));
        when(products.findByIdAndFactoryId(ID, "F006")).thenReturn(Optional.of(product));
        var service = new SalesDeliveryBatchAllocationServiceImpl(null, mock(SalesDeliveryItemRepository.class),
                mock(FinishedGoodsBatchRepository.class), mock(WarehouseResolver.class), products, null, null, null);
        assertThat(service.fifoShipmentShortfall("F006", record, item).getMessage())
                .contains("牛肉丸", "DLV-1", "2 kg").doesNotContain(ID);
        assertThat(item.getProductName()).isNull();
    }
}
