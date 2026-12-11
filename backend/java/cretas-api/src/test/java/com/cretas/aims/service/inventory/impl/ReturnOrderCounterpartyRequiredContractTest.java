package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.dto.inventory.CreateReturnOrderRequest;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.inventory.ReturnOrderItemRepository;
import com.cretas.aims.repository.inventory.ReturnOrderRepository;
import com.cretas.aims.service.finance.ArApService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * B677: 销售退货未选客户 (counterpartyId 空) 时, 原来在 requireOwnCounterparty 里 List.of(null) 抛 NPE (500);
 * 现在必须是明确的 400 中文提示, 且不查库、不写单。
 */
class ReturnOrderCounterpartyRequiredContractTest {

    private ReturnOrderRepository returnOrders;
    private CustomerRepository customers;
    private ReturnOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        returnOrders = mock(ReturnOrderRepository.class);
        customers = mock(CustomerRepository.class);
        service = new ReturnOrderServiceImpl(returnOrders, mock(ReturnOrderItemRepository.class),
                mock(ArApService.class), mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(service, "customerRepository", customers);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void salesReturnWithoutCustomerIsA400ChinesePrompt(String counterpartyId) {
        CreateReturnOrderRequest request = new CreateReturnOrderRequest();
        request.setReturnType("SALES_RETURN");
        request.setWithGoods(false);
        request.setCounterpartyId(counterpartyId);
        request.setReturnDate(LocalDate.of(2026, 12, 11));
        request.setReason("B677");

        assertThatThrownBy(() -> service.createReturnOrder("F006", request, 1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    org.assertj.core.api.Assertions.assertThat(e.getCode()).isEqualTo(400);
                    org.assertj.core.api.Assertions.assertThat(e.getMessage()).isEqualTo("请选择退货客户");
                    org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo("RETURN_CUSTOMER_REQUIRED");
                });
        verifyNoInteractions(customers);
        verify(returnOrders, never()).save(any());
    }
}
