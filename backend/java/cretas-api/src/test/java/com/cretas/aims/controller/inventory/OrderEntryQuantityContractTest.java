package com.cretas.aims.controller.inventory;

import com.cretas.aims.controller.SupplierController;
import com.cretas.aims.dto.supplier.SupplierDTO;
import com.cretas.aims.dto.inventory.CreatePurchaseOrderRequest;
import com.cretas.aims.dto.inventory.CreatePurchaseRequisitionRequest;
import com.cretas.aims.dto.inventory.CreateSalesOrderRequest;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.inventory.impl.PurchaseRequisitionServiceImpl;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.inventory.PurchaseRequisitionService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OrderEntryQuantityContractTest {
    private final PurchaseService purchase = mock(PurchaseService.class);
    private final SalesService sales = mock(SalesService.class);
    private final PurchaseRequisitionService requisitions = mock(PurchaseRequisitionService.class);
    private final SupplierService suppliers = mock(SupplierService.class);
    private final MobileService mobile = mock(MobileService.class);
    private final UserRepository users = mock(UserRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(
                        new PurchaseController(purchase, null, mobile, null, users, null, null),
                        new SalesController(sales, mobile, null, users, null, null, null, null, null, null, null, null),
                        new PurchaseRequisitionController(requisitions, mobile),
                        new SupplierController(suppliers, mobile, null, null, null))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"-5", "0", "0.001"})
    void purchaseAndSalesRejectInvalidQuantitiesBeforeInvokingService(String quantity) throws Exception {
        mvc.perform(post("/api/mobile/F006/purchase/orders").header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"supplierId":"S1","orderDate":"2026-11-24","items":[
                                 {"materialTypeId":"M1","unit":"kg","quantity":%s}]}
                                """.formatted(quantity)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("数量不得小于 0.01")));
        mvc.perform(post("/api/mobile/F006/sales/orders").header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"customerId":"C1","processingMode":"STANDARD_SALE","materialSupplyMode":"FACTORY_SUPPLIED","items":[
                                 {"productTypeId":"P1","unit":"kg","quantity":%s}]}
                                """.formatted(quantity)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("数量不得小于 0.01")));
        verifyNoInteractions(purchase, sales);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-5", "0", "null", "\"abc\""})
    void requisitionRejectsInvalidQuantitiesBeforeInvokingService(String quantity) throws Exception {
        mvc.perform(post("/api/mobile/F006/purchase-requisitions").header("Authorization", "Bearer token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestedItems\":[{\"materialTypeId\":\"M1\",\"quantity\":" + quantity + "}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("请购行数量必须大于 0")));
        verifyNoInteractions(requisitions);
    }

    @Test
    void serviceEntryPointsRejectInvalidQuantitiesWithoutMvc() {
        var purchaseLine = new CreatePurchaseOrderRequest.PurchaseOrderItemDTO();
        purchaseLine.setQuantity(BigDecimal.ZERO);
        var purchaseRequest = new CreatePurchaseOrderRequest();
        purchaseRequest.setItems(List.of(purchaseLine));
        var purchaseService = mock(PurchaseServiceImpl.class, CALLS_REAL_METHODS);
        assertEquals("items[0].quantity", assertThrows(BusinessException.class,
                () -> purchaseService.createPurchaseOrder("F006", purchaseRequest, 1L)).getHintTarget());

        var salesLine = new CreateSalesOrderRequest.SalesOrderItemDTO();
        salesLine.setQuantity(BigDecimal.ZERO);
        var salesRequest = new CreateSalesOrderRequest();
        salesRequest.setItems(List.of(salesLine));
        var salesService = mock(SalesServiceImpl.class, CALLS_REAL_METHODS);
        assertEquals("items[0].quantity", assertThrows(BusinessException.class,
                () -> salesService.createSalesOrder("F006", salesRequest, 1L)).getHintTarget());

        var requisitionRequest = new CreatePurchaseRequisitionRequest();
        requisitionRequest.setRequestedItems(List.of(Map.of("quantity", "2.125"), Map.of("quantity", "-5")));
        var requisitionService = mock(PurchaseRequisitionServiceImpl.class, CALLS_REAL_METHODS);
        var failure = assertThrows(BusinessException.class,
                () -> requisitionService.createRequisition("F006", 1L, requisitionRequest));
        assertEquals(400, failure.getCode());
        assertEquals("requestedItems[1].quantity", failure.getHintTarget());
    }

    @Test
    void supplierLifecycleAcceptsReasonsForPauseAndResume() throws Exception {
        when(suppliers.changeSupplierStatus("F006", "S1", false, "整改", 7L)).thenReturn(new SupplierDTO());
        when(suppliers.changeSupplierStatus("F006", "S1", true, "整改完成", 8L)).thenReturn(new SupplierDTO());

        mvc.perform(put("/api/mobile/F006/suppliers/S1/lifecycle").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"isActive":false,"reason":"整改","version":7}
                                """))
                .andExpect(status().isOk());
        mvc.perform(put("/api/mobile/F006/suppliers/S1/lifecycle").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"isActive":true,"reason":"整改完成","version":8}
                                """))
                .andExpect(status().isOk());
        verify(suppliers).changeSupplierStatus("F006", "S1", false, "整改", 7L);
        verify(suppliers).changeSupplierStatus("F006", "S1", true, "整改完成", 8L);
    }

    @Test
    void creatorNameComesFromTheOrderCreatorWithinTheCurrentFactory() throws Exception {
        SalesOrder order = new SalesOrder();
        order.setCreatedBy(9L);
        order.setSalesperson("业务员");
        User user = new User();
        user.setFullName("实际创建人");
        when(sales.getSalesOrderById("F006", "SO1")).thenReturn(order);
        when(users.findByIdAndFactoryId(9L, "F006")).thenReturn(Optional.of(user));

        mvc.perform(get("/api/mobile/F006/sales/orders/SO1/creator"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("实际创建人"));
        verify(users).findByIdAndFactoryId(9L, "F006");
    }
}
