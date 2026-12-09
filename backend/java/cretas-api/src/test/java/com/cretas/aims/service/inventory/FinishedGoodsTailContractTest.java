package com.cretas.aims.service.inventory;

import com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest;
import com.cretas.aims.dto.inventory.EditFinishedGoodsRequest;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FinishedGoodsTailContractTest {
    private final FinishedGoodsBatchRepository batches = mock(FinishedGoodsBatchRepository.class);
    private final ProductTypeRepository products = mock(ProductTypeRepository.class);
    private final SalesServiceImpl service = new SalesServiceImpl(null, null, null, batches, null, products, null, null);

    @Test
    void inaccessibleAndMissingHaveIdentical404OnEveryEntry() {
        when(batches.findByIdAndFactoryId(anyString(), eq("A"))).thenReturn(Optional.empty());
        when(batches.findByIdAndFactoryIdForUpdate(anyString(), eq("A"))).thenReturn(Optional.empty());
        var edit = new EditFinishedGoodsRequest(null, null, null, null);
        var adjust = new AdjustFinishedGoodsRequest(BigDecimal.ONE, "reason", AdjustFinishedGoodsRequest.ReferenceType.OTHER);
        String expected = ErrorMessages.text("finishedGoods.notFound");
        for (String id : new String[]{"foreign", "missing"}) {
            assertThat(assertThrows(ResourceNotFoundException.class, () -> service.getFinishedGoodsBatchById("A", id)).getMessage()).isEqualTo(expected);
            assertThat(assertThrows(ResourceNotFoundException.class, () -> service.editFinishedGoodsBatch("A", id, edit, 1L)).getMessage()).isEqualTo(expected);
            assertThat(assertThrows(ResourceNotFoundException.class, () -> service.adjustFinishedGoodsQuantity("A", id, adjust, 1L)).getMessage()).isEqualTo(expected);
            assertThat(assertThrows(ResourceNotFoundException.class, () -> service.voidFinishedGoodsBatch("A", id, 1L)).getMessage()).isEqualTo(expected);
        }
        verify(batches, never()).findById(anyString());
        verify(batches, never()).save(any());
        FinishedGoodsBatch own = new FinishedGoodsBatch();
        when(batches.findByIdAndFactoryId("own", "A")).thenReturn(Optional.of(own));
        assertThat(service.getFinishedGoodsBatchById("A", "own")).isSameAs(own);
    }

    @Test
    void pageSortHasDescendingIdTieBreaker() {
        when(batches.findByFactoryIdOrderByCreatedAtDesc(eq("A"), any(Pageable.class))).thenReturn(Page.empty());
        service.getFinishedGoodsBatches("A", 1, 20);
        var captor = org.mockito.ArgumentCaptor.forClass(Pageable.class);
        verify(batches).findByFactoryIdOrderByCreatedAtDesc(eq("A"), captor.capture());
        assertThat(captor.getValue().getSort().getOrderFor("createdAt").getDirection()).isEqualTo(Sort.Direction.DESC);
        assertThat(captor.getValue().getSort().getOrderFor("id"))
                .isNotNull().extracting(Sort.Order::getDirection).isEqualTo(Sort.Direction.DESC);
    }

    @Test
    void shortageLabelUsesNameOrCodeNeverInternalId() {
        ProductType p = new ProductType();
        p.setName(" "); p.setCode("SKU-12");
        when(products.findByIdAndFactoryId("internal-id", "A")).thenReturn(Optional.of(p));
        assertThat(label("Order name")).isEqualTo("Order name");
        assertThat(label(null)).isEqualTo("SKU-12");
        p.setName("Product name");
        assertThat(label(null)).isEqualTo("Product name");
        p.setName(null); p.setCode(null);
        assertThat(label(null)).isEqualTo(ErrorMessages.text("finishedGoods.unnamedProduct")).doesNotContain("internal-id");
    }

    @Test
    void notFoundUsesRequestLocale() {
        when(batches.findByIdAndFactoryId(anyString(), eq("A"))).thenReturn(Optional.empty());
        for (String language : new String[]{"zh-CN", "en-US", "it-IT"}) {
            try (var ignored = RequestLocaleContext.bind(language)) {
                String foreign = assertThrows(ResourceNotFoundException.class,
                        () -> service.getFinishedGoodsBatchById("A", "foreign")).getMessage();
                String missing = assertThrows(ResourceNotFoundException.class,
                        () -> service.getFinishedGoodsBatchById("A", "missing")).getMessage();
                assertThat(foreign).isEqualTo(missing).isEqualTo(ErrorMessages.textIn(language, "finishedGoods.notFound"));
            }
        }
    }

    private String label(String name) {
        return ReflectionTestUtils.invokeMethod(service, "finishedGoodsShortageLabel", "A", name, "internal-id");
    }
}
