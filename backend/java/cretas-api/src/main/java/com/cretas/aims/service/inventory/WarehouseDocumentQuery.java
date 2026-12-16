package com.cretas.aims.service.inventory;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class WarehouseDocumentQuery {
    private final NamedParameterJdbcTemplate jdbc;
    private final String ageSql;
    private final String documentsSql;

    public WarehouseDocumentQuery(NamedParameterJdbcTemplate jdbc) throws IOException {
        this.jdbc = jdbc;
        ageSql = new ClassPathResource("sql/inventory/finished-goods-age.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        documentsSql = new ClassPathResource("sql/inventory/warehouse-documents.sql")
                .getContentAsString(StandardCharsets.UTF_8);
    }

    public Map<String, InboundDates> inboundDates(String factoryId, String warehouseId) {
        return jdbc.query(ageSql, Map.of("factoryId", factoryId, "warehouseId", warehouseId), rs -> {
            Map<String, InboundDates> dates = new HashMap<>();
            while (rs.next()) {
                dates.put(rs.getString("root_id"), new InboundDates(
                        rs.getObject("warehouse_date", LocalDate.class),
                        rs.getObject("original_date", LocalDate.class)));
            }
            return dates;
        });
    }

    public DocumentPage documents(String factoryId, String warehouseId, LocalDate from, LocalDate to,
                                  int page, int size, boolean inventoryPrice, boolean purchasePrice) {
        var params = new MapSqlParameterSource()
                .addValue("factoryId", factoryId)
                .addValue("warehouseId", warehouseId, Types.VARCHAR)
                .addValue("fromDate", from, Types.DATE)
                .addValue("toDate", to, Types.DATE)
                .addValue("inventoryPrice", inventoryPrice)
                .addValue("purchasePrice", purchasePrice)
                .addValue("limit", size + 1)
                .addValue("offset", (long) page * size);
        List<DocumentRow> rows = jdbc.query(documentsSql, params, (rs, index) -> new DocumentRow(
                rs.getString("document_number"), rs.getString("document_type"), rs.getString("direction"),
                rs.getString("warehouse_name"), rs.getString("status"), rs.getObject("document_date", LocalDate.class),
                rs.getBigDecimal("quantity"), rs.getString("unit"), rs.getBigDecimal("amount"),
                rs.getString("quality_statuses") == null ? List.of() : List.of(rs.getString("quality_statuses").split(","))));
        return new DocumentPage(rows.size() > size ? rows.subList(0, size) : rows,
                rows.size() > size, inventoryPrice || purchasePrice);
    }

    public record InboundDates(LocalDate warehouseDate, LocalDate originalDate) {}

    public record DocumentPage(List<DocumentRow> rows, boolean hasNext, boolean showAmount) {}

    public record DocumentRow(String documentNumber, String documentType, String direction,
                              String warehouseName, String status, LocalDate documentDate,
                              BigDecimal quantity, String unit,
                              @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal amount, List<String> qualityStatuses) {
        public DocumentRow(String number, String type, String direction, String warehouse, String status,
                           LocalDate date, BigDecimal quantity, String unit, BigDecimal amount) {
            this(number, type, direction, warehouse, status, date, quantity, unit, amount, List.of());
        }
    }
}
