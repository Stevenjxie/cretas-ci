package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.TimeStatsDTO;
import com.cretas.aims.dto.ai.IntentExecuteResponse.ReadPage;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.FactoryEquipment;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.common.UnifiedDeviceType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReadPageToolResultContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private static final String TOOL_PACKAGE = "com.cretas.aims.ai.tool.impl.";
    private static final int REQUEST_WIDTH = 7;
    private static final int SERVICE_WIDTH = 13;

    record Fixture(String name, int base, int resultWidth, Map<String, Object> filters) {
        @Override public String toString() { return name; }
    }

    static Stream<Fixture> pageTools() {
        return Stream.concat(Stream.of(
                "alert.AlertActive", "alert.AlertByEquipment", "alert.AlertByLevel", "alert.AlertList",
                "crm.CustomerList", "crm.SupplierList", "crm.OrderList", "crm.OrderQuery", "equipment.EquipmentList",
                "quality.QualityReturnQuery", "quality.QualityDefectQuery", "quality.QualityCheckQuery",
                "quality.QualityRecordQuery", "returnorder.ReturnOrderList", "purchase.PurchaseOrderList",
                "transfer.TransferList", "workflow.ApprovalPendingQuery", "hr.QueryEmployeeProfile",
                "hr.AttendanceHistory", "material.MaterialBatchQuery", "processing.ProcessingBatchList"
        ).map(name -> new Fixture(name, 1, SERVICE_WIDTH, Map.of())), Stream.of(
                new Fixture("alerts.AlertEventQuery", 0, SERVICE_WIDTH, Map.of()),
                new Fixture("camera.CameraList", 0, SERVICE_WIDTH, Map.of()),
                new Fixture("camera.CameraEvents", 0, SERVICE_WIDTH, Map.of()),
                new Fixture("report.ReportSchedulingList", 0, SERVICE_WIDTH, Map.of()),
                new Fixture("shipment.ShipmentQuery", 0, SERVICE_WIDTH, Map.of()),
                new Fixture("dataop.ProductTypeQuery", 1, SERVICE_WIDTH, Map.of("productName", "fixture")),
                new Fixture("shipment.ShipmentByDate", 1, REQUEST_WIDTH,
                        Map.of("startDate", "2026-05-01", "endDate", "2026-05-31")),
                new Fixture("shipment.ShipmentByCustomer", 1, REQUEST_WIDTH, Map.of("customerId", "customer")),
                new Fixture("scale.ScaleListDevices", 1, REQUEST_WIDTH, Map.of())
        ));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pageTools")
    void actualToolExecutionReportsItsPageWidthAndBounds(Fixture fixture) throws Exception {
        AbstractBusinessTool tool = createTool(fixture);
        var params = new HashMap<>(fixture.filters());
        params.put("page", fixture.base());
        params.put("size", REQUEST_WIDTH);
        assertThat(ReadPaginationSupport.pageBase(tool)).isEqualTo(fixture.base());
        Map<String, Object> data = execute(tool, params);
        ReadPage page = ReadPaginationSupport.readPageFromResult(data);
        assertThat(page).as("page contract for tool result %s", fixture.name()).isNotNull();
        assertThat(page.page()).isEqualTo(fixture.base());
        assertThat(page.size()).isEqualTo(fixture.resultWidth());
        assertThat(page.totalPages()).isEqualTo(3L);
        assertThat(Boolean.FALSE.equals(page.hasMore())).isFalse();
    }

    static Stream<Fixture> nonPageModes() {
        return Stream.of(
                new Fixture("dataop.ProductTypeQuery", 1, 0, Map.of()),
                new Fixture("quality.QualityRecordQuery", 1, 0, Map.of("result", "PASS")),
                new Fixture("hr.AttendanceAnomaly", 1, 0, Map.of()),
                new Fixture("crm.OrderList", 1, 0, Map.of("groupBy", "customer"))
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonPageModes")
    void aggregateOrPostFilteredResultsCannotCreateAPage(Fixture fixture) throws Exception {
        var tool = createTool(fixture);
        assertThat(ReadPaginationSupport.readPageFromResult(execute(tool, fixture.filters()))).isNull();
    }

    private static AbstractBusinessTool createTool(Fixture fixture) throws ReflectiveOperationException {
        Class<?> type = Class.forName(TOOL_PACKAGE + fixture.name() + "Tool");
        var constructor = type.getConstructors()[0];
        Class<?>[] types = constructor.getParameterTypes();
        Object[] arguments = new Object[types.length];
        for (int i = 0; i < types.length; i++) arguments[i] = serviceFixture(types[i], fixture);
        var tool = (AbstractBusinessTool) constructor.newInstance(arguments);
        ReflectionTestUtils.setField(tool, "objectMapper", MAPPER);
        for (var field : type.getDeclaredFields()) {
            if (field.isAnnotationPresent(Autowired.class)) {
                Object dependency = serviceFixture(field.getType(), fixture);
                if (dependency instanceof com.cretas.aims.security.BusinessRowScope rowScope) {
                    org.mockito.Mockito.when(rowScope.recordAccessForExecution(
                                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.any()))
                            .thenAnswer(call -> new com.cretas.aims.security.BusinessRowScope.RecordAccess(
                                    List.of(7L), call.getArgument(2), true));
                }
                ReflectionTestUtils.setField(tool, field.getName(), dependency);
            }
        }
        return tool;
    }

    private static Object serviceFixture(Class<?> type, Fixture fixture) {
        return mock(type, invocation -> {
            var method = invocation.getMethod();
            if (method.getReturnType() == TimeStatsDTO.class) return new TimeStatsDTO();
            if ("transfer.TransferList".equals(fixture.name()) && method.getName().equals("getTransfers")) {
                assertThat(invocation.getArgument(1, Integer.class)).isEqualTo(fixture.base());
            }
            if (method.getReturnType() == PageResponse.class) {
                return PageResponse.of(List.of(), fixture.base(), SERVICE_WIDTH, 39L);
            }
            if (method.getReturnType() == Page.class) {
                return new PageImpl<>(List.of(), org.springframework.data.domain.PageRequest.of(0, SERVICE_WIDTH), 39);
            }
            if ("shipment.ShipmentByDate".equals(fixture.name()) || "shipment.ShipmentByCustomer".equals(fixture.name())) {
                if (method.getName().equals("getByDateRange") || method.getName().equals("getByCustomer")) {
                    return Collections.nCopies(21, new ShipmentRecord());
                }
            }
            if ("scale.ScaleListDevices".equals(fixture.name()) && method.getName().equals("findByFactoryId")) {
                var scale = mock(FactoryEquipment.class);
                when(scale.getUnifiedDeviceType()).thenReturn(UnifiedDeviceType.SCALE);
                return Collections.nCopies(21, scale);
            }
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> execute(AbstractBusinessTool tool, Map<String, Object> params) throws Exception {
        String json = tool.execute(ToolCall.of("read-page-fixture", tool.getToolName(), MAPPER.writeValueAsString(params)),
                Map.of("factoryId", "F001", "userId", 7L, "userRole", "factory_super_admin"));
        Map<String, Object> result = MAPPER.readValue(json, Map.class);
        assertThat(result.get("success")).as(json).isEqualTo(true);
        return (Map<String, Object>) result.get("data");
    }
}
