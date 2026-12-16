package com.cretas.aims.service.reports;

import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.service.production.PendingProductionCost;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.cretas.aims.service.reports.OperatingReportSnapshot.*;

class OperatingReportNumericSafetyContractTest {
    @Test void modelMayOnlySelectExistingMetricReferencesAndEnums(){
        var codec=new OperatingReportCodec(new ObjectMapper());
        var snapshot=new OperatingReportSnapshot(SCHEMA,Status.SUCCESS,"daily","2026-01-01","2026-01-01","2026-01-01",List.of(),
                List.of(new Section("profit","毛利",true,"query",List.of(new Metric("profit","毛利",BigDecimal.TEN,"元",null,null,"query.profit")))),List.of(),null);
        String valid="{\"insights\":[{\"kind\":\"REVIEW_RECORDED_VALUE\",\"metricId\":\"profit\",\"action\":\"REVIEW_PROFIT\"}]}";
        assertEquals(1,codec.parseInsights(valid,snapshot).size());
        for(String text:List.of("毛利率提高百分之五。","销售額增加壹佰元。","增幅½","one hundred dollars","99999元")){
            String invalid="{\"insights\":[{\"kind\":\"REVIEW_RECORDED_VALUE\",\"metricId\":\"profit\",\"action\":\"REVIEW_PROFIT\",\"text\":\""+text+"\"}]}";
            assertThrows(IllegalArgumentException.class,()->codec.parseInsights(invalid,snapshot));
            assertThrows(IllegalArgumentException.class,()->codec.parseInsights(text,snapshot));
        }
        assertThrows(IllegalArgumentException.class,()->codec.parseInsights(valid.replace("profit\"","unknown\""),snapshot));
        assertThrows(IllegalArgumentException.class,()->codec.parseInsights(valid.replace("REVIEW_RECORDED_VALUE","MISSING_VALUE"),snapshot));
    }
    @Test void fullProductGroupsRetainProfitExtremesBeyondPythonDisplayLimit(){
        List<Map<String,Object>> rows=new ArrayList<>();
        for(int i=0;i<200;i++)rows.add(row("p"+i,"100","0"));
        rows.add(row("true-profit-leader","100000","50000"));
        Map<String,Object> payload=OperatingReportGrossMarginQuery.payload(rows,false);
        @SuppressWarnings("unchecked") var rank=(List<Map<String,Object>>)payload.get("rank");
        assertEquals(201,rank.size());
        assertTrue(rank.stream().anyMatch(p->p.get("productTypeId").equals("true-profit-leader")&&new BigDecimal("50000").equals(p.get("grossProfit"))));
    }
    @Test void reportAdapterUsesExactlyTheExistingSalesPresetAggregatePredicateAndExpressions()throws Exception{
        Path path=Path.of("../../python/smartbi/api/sales_preset.py");
        assertTrue(Files.isRegularFile(path),"Canonical Python source must be present");
        String source=Files.readString(path);
        int method=source.indexOf("async def gross_margin(");
        int start=source.indexOf("SELECT soi.product_type_id",method);
        int end=source.indexOf("\"\"\"",start);
        String canonical=source.substring(start,end).replace("$1","?").replace("$2","?").replace("$3","?");
        String expected = OperatingReportGrossMarginQuery.SQL
                .replace("FROM sales_order_items soi", "FROM margin_items soi")
                .replace("0 AS pending_count", "COALESCE(SUM(soi.pending_count), 0) AS pending_count");
        assertEquals(normalize(canonical),normalize(expected));
        assertFalse(OperatingReportGrossMarginQuery.SQL.toLowerCase().contains("limit"));
    }
    @Test void pendingCostMessagesRemainLocalizedThroughFetchAndRendering() {
        var day = java.time.LocalDate.of(2026,12,15);
        var jdbc = mock(JdbcTemplate.class);
        var costs = mock(PendingProductionCost.class);
        var query = new OperatingReportGrossMarginQuery(jdbc, costs);
        var item = row("mixed", "119", "6");
        when(jdbc.queryForList(OperatingReportGrossMarginQuery.SQL, "F006", java.sql.Date.valueOf(day),
                java.sql.Date.valueOf(day))).thenReturn(List.of(item));
        for (String language : List.of("en-US", "it-IT", "zh-CN")) {
            try (var ignored = RequestLocaleContext.bind(language)) {
                String full = switch (language) {
                    case "en-US" -> "Production cost pending on 2 shipment line(s). Gross profit and gross margin percentage are unavailable.";
                    case "it-IT" -> "Costo di produzione in attesa per 2 righe di spedizione. Margine lordo e margine lordo percentuale non disponibili.";
                    default -> "2 条发货明细成本待补，暂无法计算完整毛利和毛利率。";
                };
                for (int lines : List.of(2, 0)) {
                    item.put("pending_count", lines);
                    for (int plans : List.of(0, 3)) {
                        when(costs.countStoppedPlans("F006", day, day)).thenReturn(plans);
                        var result = query.fetch("F006", day, day);
                        assertEquals(lines + plans, result.get("pendingProductionCostCount"));
                        String message = (String) result.get("pendingProductionCostMessage");
                        if (lines > 0) assertTrue(message.startsWith(full), message);
                        if (plans > 0) assertTrue(message.endsWith(PendingProductionCost.message(plans)), message);
                        if (lines + plans == 0) assertNull(message);
                        var snapshot = new OperatingReportAssembler().assemble(new OperatingReportAssembler.Input(
                                "daily",day,day,day.toString(),List.of(),Map.of(),Map.of(),Map.of(),Map.of(),
                                result,result,List.of(),Map.of(),List.of(),Map.of()));
                        var margin = snapshot.sections().stream().filter(s -> s.id().equals("margin")).findFirst().orElseThrow();
                        if (!language.equals("zh-CN")) assertFalse(margin.basis().matches(".*[一-龥。].*"), margin.basis());
                        if (lines > 0) {
                            assertEquals(message, margin.basis());
                            assertTrue(new OperatingReportCodec(new ObjectMapper()).render(snapshot, true).contains(full));
                            for (String id : List.of("margin.profit", "margin.rate", "marginHigh.mixed.rate")) {
                                assertEquals(full, snapshot.sections().stream().flatMap(s -> s.metrics().stream())
                                        .filter(m -> m.id().equals(id)).findFirst().orElseThrow().missingReason());
                            }
                        }
                    }
                }
            }
        }
    }

    @Test void pendingCostsSurviveVisibleScopeRecalculationAndSignalMissingCost() {
        var mixed = row("mixed", "119", "6");
        mixed.put("pending_count", 2);
        mixed.put("costed_revenue", new BigDecimal("20"));
        var payload = OperatingReportGrossMarginQuery.payload(List.of(mixed, row("known","20","6")), false);
        var visible = OperatingReportGrossMarginQuery.withoutProducts(payload, Set.of("known"), Set.of("known"), true);
        assertEquals(2, visible.get("pendingProductionCostCount"));
        var day = java.time.LocalDate.of(2026,12,15);
        var snapshot = new OperatingReportAssembler().assemble(new OperatingReportAssembler.Input(
                "daily",day,day,day.toString(),List.of(),Map.of(),Map.of(),Map.of(),Map.of(),
                visible,visible,List.of(),Map.of(),List.of(),Map.of()));
        Map<String,Metric> metrics = new HashMap<>();
        snapshot.sections().forEach(s -> s.metrics().forEach(v -> metrics.put(v.id(), v)));
        for (String key : List.of("margin.profit","margin.rate","marginHigh.mixed.rate","profitLow.mixed.profit")) {
            assertNull(metrics.get(key).value());
            assertTrue(metrics.get(key).missingReason().contains("成本待补"));
        }
        assertFalse(OperatingReportCodec.signalGaps(metrics).isEmpty());
        var known = OperatingReportGrossMarginQuery.withoutProducts(payload, Set.of("mixed"), Set.of("mixed"), false);
        assertEquals(0, known.get("pendingProductionCostCount"));
        assertEquals(new BigDecimal("14"), ((Map<?,?>) known.get("summary")).get("grossProfit"));
    }

    private Map<String,Object> row(String id,String revenue,String cost){Map<String,Object> row=new HashMap<>();row.put("product_type_id",id);row.put("product_name",id);row.put("revenue",new BigDecimal(revenue));row.put("costed_revenue",new BigDecimal(revenue));row.put("cost",new BigDecimal(cost));row.put("costed_line_count",1);return row;}
    private String normalize(String text){return text.strip().replaceAll("\\s+"," ");}
}
