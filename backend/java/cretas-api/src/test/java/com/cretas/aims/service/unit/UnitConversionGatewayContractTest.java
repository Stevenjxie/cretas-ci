package com.cretas.aims.service.unit;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import com.cretas.aims.entity.unit.ProductUnitConversion;
import com.cretas.aims.repository.MaterialPackagingHierarchyRepository;
import com.cretas.aims.repository.config.UnitOfMeasurementRepository;
import com.cretas.aims.repository.material.MaterialPackagingSpecRepository;
import com.cretas.aims.repository.unit.ProductUnitConversionRepository;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UnitConversionGatewayContractTest {
    private final UnitConversionGateway gateway = new UnitConversionGateway(TestUnitContractFactory.contract());

    private UnitConversionContext context(String from, String to) {
        return new UnitConversionContext("factory-a", "product-a", from, to,
                LocalDateTime.of(2026, 1, 1, 0, 0), null, 6, RoundingMode.HALF_UP);
    }

    @Test void massConversionAndMissingConfiguration() {
        assertEquals(0, new BigDecimal("1000").compareTo(gateway.convertOrThrow(BigDecimal.ONE, context("kg", "g"), "产品 A")));
        BusinessException error = assertThrows(BusinessException.class,
                () -> gateway.convertOrThrow(BigDecimal.ONE, context("个", "kg"), "产品 A"));
        assertEquals("UNIT_CONVERSION_MISSING", error.getErrorCode());
        assertTrue(error.getMessage().contains("产品 A"));
        assertTrue(error.getMessage().contains("未配置"));
    }

    @Test void productGraphIsScopedByFactoryAndConvertsCasesToBoxes() {
        var units = mock(UnitOfMeasurementRepository.class);
        var conversions = mock(ProductUnitConversionRepository.class);
        var at = LocalDateTime.of(2026, 1, 1, 0, 0);
        var row = ProductUnitConversion.builder().id("case-box").factoryId("factory-a")
                .productTypeId("product-a").fromUnitCode("case").toUnitCode("box")
                .factor(new BigDecimal("12")).sourceType(ProductUnitConversion.SourceType.MANUAL)
                .primarySalesConversion(false).effectiveFrom(at.minusDays(1)).version(1L).build();
        when(conversions.findEffectiveByFactoryIdAndProductTypeIdAt("factory-a", "product-a", at))
                .thenReturn(List.of(row));
        var realGateway = new UnitConversionGateway(new UnitContractServiceImpl(units, conversions,
                mock(MaterialPackagingHierarchyRepository.class), mock(MaterialPackagingSpecRepository.class)));
        assertEquals(0, new BigDecimal("24").compareTo(realGateway.convertOrThrow(
                new BigDecimal("2"), context("case", "box"), "产品 A")));
        verify(conversions).findEffectiveByFactoryIdAndProductTypeIdAt("factory-a", "product-a", at);
        assertThrows(BusinessException.class, () -> realGateway.convertOrThrow(BigDecimal.ONE,
                new UnitConversionContext("factory-b", "product-a", "case", "box", at, null, 6,
                        RoundingMode.HALF_UP), "产品 A"));
    }

    @Test void ambiguousConversionIsNotReportedAsMissing() {
        var ambiguous = new UnitConversionResult(UnitConversionStatus.AMBIGUOUS_CONVERSION,
                BigDecimal.ONE, "case", "box", List.of(), null, null, null);
        BusinessException error = assertThrows(BusinessException.class,
                () -> gateway.requireConverted(ambiguous, context("case", "box"), "产品 A"));
        assertEquals("UNIT_CONVERSION_AMBIGUOUS", error.getErrorCode());
        assertTrue(error.getMessage().contains("冲突"));
    }

    @Test void legacyEntryDelegatesAndDoesNotInventConversion() {
        var legacy = TestUnitContractFactory.legacyFacade();
        assertEquals(0, new BigDecimal("1000").compareTo(legacy.convert(BigDecimal.ONE, "kg", "g")));
        assertNull(legacy.convert(BigDecimal.ONE, "个", "kg"));
        assertThrows(NoSuchMethodException.class, () -> legacy.getClass().getMethod(
                "convertOrSame", BigDecimal.class, String.class, String.class));
    }

    @Test void missingConfigurationIsLocalizedWithObjectAndUnits() {
        for (String language : List.of("zh-CN", "en-US", "it-IT")) {
            for (String key : List.of("unitConversion.unconfigured", "unitConversion.feedCountMissing",
                    "unitConversion.feedMismatch", "unitConversion.purchaseSnapshotRequired")) {
                String message = ErrorMessages.textIn(language, key,
                        "subject", "Flour", "from", "case", "to", "kg");
                assertTrue(message.contains("Flour") && message.contains("case") && message.contains("kg"));
                assertFalse(message.contains("{subject}"));
            }
            String reversal = ErrorMessages.textIn(language, "unitConversion.reverseSnapshotRequired",
                    "subject", "SFI-INTERNAL-TEST-ID", "unit", "INTERNAL-UNIT-TEST-ID");
            assertFalse(reversal.isBlank());
            assertFalse(reversal.contains("SFI-INTERNAL-TEST-ID") || reversal.contains("INTERNAL-UNIT-TEST-ID"));
        }
    }

    @Test void finishedGoodsEntryUsesRecordedMassAndRejectsUnknownUnits() {
        assertEquals(0, new BigDecimal("2").compareTo(
                com.cretas.aims.service.inventory.FgQuantityUnitConverter.convert(
                        BigDecimal.ONE, "kg", "box", new BigDecimal("500"))));
        assertNull(com.cretas.aims.service.inventory.FgQuantityUnitConverter.convert(
                BigDecimal.ONE, "box", "kg", null));
        assertNull(com.cretas.aims.service.inventory.FgQuantityUnitConverter.convert(
                BigDecimal.ONE, null, null, null));
        assertNull(com.cretas.aims.service.inventory.FgQuantityUnitConverter.convert(
                BigDecimal.ONE, "", "", null));
        assertNull(com.cretas.aims.service.inventory.FgQuantityUnitConverter.convert(
                BigDecimal.ONE, "unknown", "other", null));
        assertEquals(BigDecimal.ONE, com.cretas.aims.service.inventory.FgQuantityUnitConverter.convert(
                BigDecimal.ONE, " CUSTOM-UNIT ", "custom-unit", null));
    }

    @Test void feedAndRestockEntriesUseRecordedMassAndRejectUnknown() {
        assertEquals(0, new BigDecimal("4500").compareTo(
                com.cretas.aims.service.restock.RestockUnitConverter.kgToBox(
                        new BigDecimal("540"), new BigDecimal("120"))));
        assertEquals(0, new BigDecimal("2").compareTo(
                com.cretas.aims.service.inventory.FeedUnitConverter.feedKgToSourceUnit(
                        BigDecimal.ONE, "box", new BigDecimal("500"))));
        assertNull(com.cretas.aims.service.restock.RestockUnitConverter.kgToBox(BigDecimal.ONE, null));
        assertNull(com.cretas.aims.service.restock.RestockUnitConverter.kgToBox(
                new BigDecimal("0.001"), new BigDecimal("1000")));
        assertNull(com.cretas.aims.service.inventory.FeedUnitConverter.feedKgToSourceUnit(
                new BigDecimal("0.001"), "box", new BigDecimal("1000")));
        assertNull(com.cretas.aims.service.inventory.FeedUnitConverter.feedKgToSourceUnit(
                BigDecimal.ONE, "mystery", null));
        assertNull(com.cretas.aims.service.inventory.FeedUnitConverter.feedKgToSourceUnit(
                BigDecimal.ONE, "大盒", new BigDecimal("500")));
        assertNull(com.cretas.aims.service.inventory.FeedUnitConverter.feedKgToSourceUnit(
                BigDecimal.ONE, "箱", new BigDecimal("500")));
        assertEquals(0, new BigDecimal("1000").compareTo(
                com.cretas.aims.service.inventory.FeedUnitConverter.feedKgToSourceUnit(
                        BigDecimal.ONE, "g", null)));
    }
}
