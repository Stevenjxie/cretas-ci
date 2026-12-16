package com.cretas.aims.service.reports;

import com.cretas.aims.service.finance.FinanceReportText;
import com.cretas.aims.service.production.PendingProductionCost;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.sql.Date;
import java.util.*;
import static com.cretas.aims.service.reports.OperatingReportAssembler.*;

/** Report-only adapter: original sales_preset aggregate SQL, without its display limit. */
@Component
public class OperatingReportGrossMarginQuery {
    private static final String SQL_TEMPLATE = """

            SELECT soi.product_type_id,
                   MAX(soi.product_name) AS product_name,
                   MAX(soi.unit) AS unit,
                   SUM(COALESCE(soi.quantity, 0)) AS total_qty,
                   COUNT(DISTINCT soi.sales_order_id) AS order_count,
                   COUNT(*) AS line_count,
                   %6$s AS pending_count,
                   COUNT(*) FILTER (WHERE soi.unit_price IS NULL) AS missing_price_line_count,
                   COUNT(*) FILTER (WHERE soi.unit_price IS NOT NULL
                                      AND soi.cost_unit_price IS NOT NULL%1$s) AS costed_line_count,
                   COUNT(*) FILTER (WHERE soi.unit_price IS NOT NULL
                                      AND soi.cost_unit_price = 0%1$s) AS zero_cost_line_count,
                   SUM(COALESCE(soi.quantity, 0) * soi.unit_price
                       * (1 - COALESCE(soi.discount_rate, 0) / 100))
                     FILTER (WHERE soi.unit_price IS NOT NULL) AS revenue,
                   SUM(COALESCE(soi.quantity, 0) * soi.unit_price
                       * (1 - COALESCE(soi.discount_rate, 0) / 100))
                     FILTER (WHERE soi.unit_price IS NOT NULL
                               AND soi.cost_unit_price IS NOT NULL%1$s) AS costed_revenue,
                   SUM(COALESCE(soi.quantity, 0) * soi.cost_unit_price)
                     FILTER (WHERE soi.unit_price IS NOT NULL
                               AND soi.cost_unit_price IS NOT NULL%1$s) AS cost
            FROM sales_order_items soi%7$s
            JOIN sales_orders so ON so.id = soi.sales_order_id
            WHERE so.factory_id = %2$s AND so.order_date BETWEEN %3$s AND %4$s
              AND so.status NOT IN ('DRAFT', 'CANCELLED')
              AND so.deleted_at IS NULL
              AND soi.deleted_at IS NULL%5$s
            GROUP BY soi.product_type_id
            
            """;
    private static final String CHANNEL_WHERE = """
              AND TRIM(so.cf_smartbi_sales_channel) = :channel
              AND EXISTS (
                  SELECT 1
                  FROM canvas_dynamic_field cdf
                  WHERE cdf.factory_id = so.factory_id
                    AND cdf.module_code = 'sales_order'
                    AND cdf.field_code = 'smartbi_sales_channel'
                    AND cdf.status = 'ACTIVE'
                  GROUP BY cdf.factory_id
                  HAVING COUNT(*) = 1
                     AND COUNT(*) FILTER (WHERE cdf.field_type = 'TEXT'
                         AND cdf.column_name = 'cf_smartbi_sales_channel'
                         AND jsonb_extract_path_text(cdf.config, 'smartbiSemantic') = 'sales_channel.v1') = 1
              )
            """;
    // Collapse multiple pending shipments per item before joining, so revenue is counted once.
    private static final String PENDING_JOIN = """
             LEFT JOIN (
                 SELECT item_id, COUNT(*) AS pending_count
                 FROM unnest(ARRAY[ :pendingOrderItems ]::bigint[]) AS lines(item_id)
                 GROUP BY item_id
             ) pending ON pending.item_id = soi.id
            """;
    public static final String SQL = SQL_TEMPLATE.formatted("", "?", "?", "?", "", "0", "");
    private static String scopedSql(boolean pending, String channelWhere) {
        return SQL_TEMPLATE.formatted(pending ? " AND pending.item_id IS NULL" : "",
                ":factoryId", ":startDate", ":endDate", channelWhere,
                pending ? "COALESCE(SUM(pending.pending_count), 0)" : "0", pending ? PENDING_JOIN : "");
    }
    private final JdbcTemplate jdbc;
    private final PendingProductionCost pendingProductionCost;
    public OperatingReportGrossMarginQuery(JdbcTemplate jdbc, PendingProductionCost pendingProductionCost) {
        this.jdbc = jdbc;
        this.pendingProductionCost = pendingProductionCost;
    }
    public Map<String,Object> fetch(String factoryId,LocalDate start,LocalDate end){
        List<Long> pendingOrderItems = pendingOrderItems(factoryId, start, end);
        List<Map<String,Object>> rows = pendingOrderItems.isEmpty()
                ? jdbc.queryForList(SQL, factoryId, Date.valueOf(start), Date.valueOf(end))
                : new NamedParameterJdbcTemplate(jdbc).queryForList(scopedSql(true, ""),
                        Map.of("factoryId", factoryId, "startDate", start, "endDate", end,
                                "pendingOrderItems", pendingOrderItems));
        var result = new LinkedHashMap<>(payload(rows, false));
        int plans = pendingProductionCost.countStoppedPlans(factoryId, start, end);
        if (plans > 0) {
            // A stopped plan is not a shipment line. Keep both counts in their own units.
            result.put("pendingProductionCostCount", plans + pendingCount(result));
            result.merge("pendingProductionCostMessage", PendingProductionCost.message(plans),
                    (shipments, stopped) -> shipments + " " + stopped);
        }
        return result;
    }

    /** Aggregate only the order lines captured for an enabled, explicit sales channel. */
    public Map<String, Object> fetchForChannel(String factoryId, LocalDate start, LocalDate end, String channel) {
        List<Long> pendingOrderItems = pendingOrderItems(factoryId, start, end);
        var parameters = new MapSqlParameterSource()
                .addValue("factoryId", factoryId)
                .addValue("startDate", start)
                .addValue("endDate", end)
                .addValue("channel", channel);
        if (!pendingOrderItems.isEmpty()) {
            parameters.addValue("pendingOrderItems", pendingOrderItems);
        }
        String sql = scopedSql(!pendingOrderItems.isEmpty(), CHANNEL_WHERE);
        return payload(new NamedParameterJdbcTemplate(jdbc).queryForList(sql, parameters), false);
    }

    private List<Long> pendingOrderItems(String factoryId, LocalDate start, LocalDate end) {
        return pendingProductionCost.findPendingShipmentLinesByOrderDate(factoryId, start, end)
                .stream().map(PendingProductionCost.PendingShipmentLine::salesOrderItemId)
                .filter(Objects::nonNull).toList();
    }

    public static int pendingCount(Map<String, Object> row) {
        return row.get("pendingProductionCostCount") instanceof Number count ? count.intValue() : 0;
    }

    public static String pendingReason(int count) {
        return FinanceReportText.pendingShipmentCost(count);
    }

    public static Map<String,Object> payload(List<Map<String,Object>> rows,boolean ascending){
        List<Map<String,Object>> products=new ArrayList<>();
        for(Map<String,Object> row:rows){
            Map<String,Object> product=new LinkedHashMap<>();
            BigDecimal rowRevenue=zero(number(row.get("revenue")));
            BigDecimal rowCostedRevenue=zero(number(row.get("costed_revenue")));
            BigDecimal rowCost=number(row.get("cost"));
            BigDecimal costedLines=number(row.get("costed_line_count"));
            int pending = row.get("pending_count") instanceof Number n ? n.intValue() : 0;
            product.put("pendingProductionCostCount", pending);
            if(pending > 0 || costedLines==null||costedLines.signum()==0) rowCost=null;
            BigDecimal profit=rowCost==null?null:rowCostedRevenue.subtract(rowCost);
            BigDecimal margin=ratio(profit,rowCostedRevenue);
            product.put("productTypeId",row.get("product_type_id"));product.put("productName",row.get("product_name"));
            product.put("unit",row.get("unit"));product.put("quantity",row.get("total_qty"));
            product.put("orderCount",row.get("order_count"));product.put("lineCount",row.get("line_count"));
            product.put("costedLineCount",costedLines);product.put("zeroCostLineCount",number(row.get("zero_cost_line_count")));product.put("missingPriceLineCount",number(row.get("missing_price_line_count")));product.put("revenue",rowRevenue);product.put("costedRevenue",rowCostedRevenue);
            product.put("cost",rowCost);product.put("grossProfit",profit);product.put("marginRate",margin);
            product.put("costCoverage",ratio(rowCostedRevenue,rowRevenue)); products.add(product);
        }
        return summarize(products,ascending);
    }
    /**
     * 产品行 → 排序 + 汇总。汇总只在给定的行上逐行累加 —— 工艺保密的 AI 版本先去掉保密行再调这里,
     * 不做「总数 − 保密」(Steve 10-28)。
     */
    public static Map<String,Object> summarize(List<Map<String,Object>> rows,boolean ascending){
        List<Map<String,Object>> products=new ArrayList<>(rows);
        BigDecimal revenue=BigDecimal.ZERO,costedRevenue=BigDecimal.ZERO,cost=BigDecimal.ZERO;
        int costedProducts=0,costsPresent=0,pending=0;
        for(Map<String,Object> product:products){
            pending += pendingCount(product);
            BigDecimal rowCost=number(product.get("cost"));
            revenue=revenue.add(zero(number(product.get("revenue"))));costedRevenue=costedRevenue.add(zero(number(product.get("costedRevenue"))));
            if(rowCost!=null){cost=cost.add(rowCost);costsPresent++;} if(number(product.get("marginRate"))!=null)costedProducts++;
        }
        products.sort(Comparator.comparing((Map<String,Object> p)->number(p.get("marginRate")),Comparator.nullsLast(ascending?Comparator.<BigDecimal>naturalOrder():Comparator.<BigDecimal>reverseOrder())));
        Map<String,Object> summary=new LinkedHashMap<>();
        summary.put("pendingProductionCostCount", pending);
        BigDecimal totalCost=pending > 0 || costsPresent==0?null:cost,profit=totalCost==null?null:costedRevenue.subtract(totalCost);
        summary.put("productCount",products.size());summary.put("costedProductCount",costedProducts);summary.put("revenue",revenue);
        summary.put("costedRevenue",costedRevenue);summary.put("cost",totalCost);summary.put("grossProfit",profit);
        summary.put("marginRate",ratio(profit,costedRevenue));summary.put("costCoverage",ratio(costedRevenue,revenue));
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("rank", products);
        result.put("summary", summary);
        result.put("pendingProductionCostCount", pending);
        if (pending > 0) result.put("pendingProductionCostMessage", pendingReason(pending));
        return result;
    }
    /**
     * 给大模型的版本: 去掉保密产品的行 (本厂有保密产品而行认不出产品时同样去掉), 汇总在剩下的行上重算。
     * {@code excludedRowCount} = 去掉了几行; {@code excludedProtectedProductCount} = 其中真正受保护的产品个数
     * (只数 {@code protectedIds} 里的, 计划锚点 / 同计划普通产品不算)。
     */
    @SuppressWarnings("unchecked")
    public static Map<String,Object> withoutProducts(Map<String,Object> payload,Set<String> excluded,Set<String> protectedIds,boolean ascending){
        List<Map<String,Object>> rank=payload.get("rank") instanceof List<?> list?(List<Map<String,Object>>)list:List.of();
        List<Map<String,Object>> kept=new ArrayList<>();
        Set<String> dropped=new LinkedHashSet<>();
        for(Map<String,Object> row:rank){
            Object id=row.get("productTypeId");
            if(!excluded.isEmpty()&&(id==null||excluded.contains(id.toString()))){dropped.add(String.valueOf(id));continue;}
            kept.add(row);
        }
        Map<String,Object> result=new LinkedHashMap<>(summarize(kept,ascending));
        if (excluded.isEmpty()) {
            if (payload.containsKey("pendingProductionCostCount")) {
                result.put("pendingProductionCostCount", payload.get("pendingProductionCostCount"));
            }
            if (payload.containsKey("pendingProductionCostMessage")) {
                result.put("pendingProductionCostMessage", payload.get("pendingProductionCostMessage"));
            }
        }
        result.put("excludedRowCount",dropped.size());
        dropped.retainAll(protectedIds);
        result.put("excludedProtectedProductCount",dropped.size());
        return result;
    }
    private static BigDecimal zero(BigDecimal value){return value==null?BigDecimal.ZERO:value;}
}
