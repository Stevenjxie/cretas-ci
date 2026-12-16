package com.cretas.aims.service.inventory;

import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery.DocumentRow;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery.InboundDates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class WarehouseDocumentQueryPostgresContractTest {
    private static final String SCHEMA = """
        CREATE TEMP TABLE finished_goods_batches (id varchar(191), factory_id varchar(191), warehouse_id varchar(64),
            unit text, deleted_at timestamp, status text);
        CREATE TEMP TABLE internal_transfers (id varchar(191), transfer_number text, status text,
            source_factory_id text, target_factory_id text, source_warehouse_id text, target_warehouse_id text,
            shipped_at timestamp, received_at timestamp, total_amount numeric, deleted_at timestamp);
        CREATE TEMP TABLE internal_transfer_items (id bigint, transfer_id text, source_batch_id varchar(191),
            target_batch_id varchar(191), quantity numeric, received_quantity numeric, unit text, deleted_at timestamp);
        CREATE TEMP TABLE warehouse_transfer_movements (factory_id text, transfer_id text, transfer_item_id bigint,
            kind text, source_batch_id varchar(191), deleted_at timestamp, created_at timestamp, quantity numeric, unit text);
        CREATE TEMP TABLE finished_goods_inbound_ledger (id bigint, factory_id text, finished_goods_batch_id text,
            batch_number text, source_type text, source_ref_id text, quantity numeric, unit text,
            occurred_at timestamp, deleted_at timestamp);
        CREATE TEMP TABLE production_settlements (id varchar(191), factory_id text, finished_goods_batch_id text,
            plan_number text, warehouse_received_at timestamp, warehouse_received_quantity numeric, deleted_at timestamp);
        CREATE TEMP TABLE production_plans (id text, factory_id text, plan_number text);
        CREATE TEMP TABLE purchase_receive_records (id varchar(191), factory_id text, receive_number text,
            warehouse_id text, status text, receive_date date, total_amount numeric, deleted_at timestamp);
        CREATE TEMP TABLE purchase_receive_items (receive_record_id text, received_quantity numeric, unit text, deleted_at timestamp);
        CREATE TEMP TABLE factory_stocktakes (id text, factory_id text, stocktake_no text, warehouse_id text,
            status text, applied_at timestamp, initiated_at timestamp, deleted_at timestamp);
        CREATE TEMP TABLE factory_stocktake_items (stocktake_id text, difference_qty numeric,
            quantity_unit text, deleted_at timestamp);
        CREATE TEMP TABLE semi_finished_stocktakes (id text, factory_id text, stocktake_no text,
            status text, applied_at timestamp, initiated_at timestamp, deleted_at timestamp);
        CREATE TEMP TABLE semi_finished_stocktake_items (stocktake_id text, difference_qty numeric, unit text, deleted_at timestamp);
        CREATE TEMP TABLE material_batches (id text, factory_id text, warehouse_id text, quantity_unit text);
        CREATE TEMP TABLE disposal_records (id bigint, factory_id text, finished_goods_batch_id text, material_batch_id text,
            approval_status text, disposal_date timestamp, disposal_quantity numeric, deleted_at timestamp);
        CREATE TEMP TABLE sales_delivery_records (id varchar(191), factory_id text, delivery_number text, status text,
            delivery_date date, total_amount numeric, record_role text, deleted_at timestamp);
        CREATE TEMP TABLE sales_delivery_items (id bigint, delivery_record_id text, finished_goods_batch_id text,
            source_warehouse_code text, delivered_quantity numeric, unit text, deleted_at timestamp);
        CREATE TEMP TABLE sales_delivery_item_batch_allocations (factory_id text, delivery_item_id text,
            finished_goods_batch_id text, allocated_qty numeric, unit text, deleted_at timestamp);
        CREATE TEMP TABLE factory_warehouses (id text, factory_id text, code text, name text, deleted_at timestamp);
        """;

    @Test
    void originalDateFollowsSameTenantTransferAndMissingTimeStaysUnknown() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.jdbc.execute("""
                INSERT INTO finished_goods_batches VALUES
                    ('a','F1','W0','盒',NULL), ('b','F1','W1','盒',NULL),
                    ('c','F1','W1','盒',NULL), ('d','F1','W1','盒',NULL),
                    ('missing','F1','W1','盒',NULL), ('foreign','F2','W1','盒',NULL);
                INSERT INTO internal_transfers VALUES
                    ('t1','TR-1','CONFIRMED','F1','F1','W0','W1','2026-12-07','2026-12-08',1,NULL),
                    ('t2','TR-2','CONFIRMED','F2','F1','W2','W1','2026-12-07','2026-12-08',1,NULL);
                INSERT INTO internal_transfer_items VALUES
                    (1,'t1','a','b',1,1,'盒',NULL), (2,'t2','foreign','c',1,1,'盒',NULL);
                INSERT INTO finished_goods_inbound_ledger VALUES
                    (1,'F1','a','A','PRODUCTION_RECEIPT','P1',1,'盒','2026-12-01',NULL),
                    (2,'F1','b','B','TRANSFER_IN','TR-1',1,'盒','2026-12-08',NULL),
                    (3,'F1','b','B','PRODUCTION_RECEIPT_APPEND','P1',1,'盒','2026-12-09',NULL),
                    (4,'F2','foreign','X','PRODUCTION_RECEIPT','P2',1,'盒','2026-11-01',NULL),
                    (5,'F1','missing','M','PRODUCTION_RECEIPT','P3',1,'盒','2026-12-05','2026-12-06');
                INSERT INTO production_settlements VALUES ('s1','F1','d','P4','2026-12-03',1,NULL);
                """);
            var dates = fixture.query.inboundDates("F1", "W1");
            assertThat(dates).doesNotContainKey("foreign");
            assertThat(dates.get("missing")).isEqualTo(new InboundDates(null, null));
            assertThat(dates.get("b")).isEqualTo(new InboundDates(date(9), date(1)));
            assertThat(dates.get("c")).isEqualTo(new InboundDates(date(8), null));
            assertThat(dates.get("d")).isEqualTo(new InboundDates(date(3), date(3)));
        }
    }

    @Test
    void documentsRespectTenantWarehousePeriodUnitsPaginationAndPriceGrant() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.jdbc.execute("""
                INSERT INTO factory_warehouses VALUES ('W1','F1','C1','总仓',NULL), ('W2','F1','C2','二仓',NULL),
                    ('FX','F2','C1','Other',NULL);
                INSERT INTO purchase_receive_records VALUES
                    ('pr','F1','PR-1','W1','CONFIRMED','2026-12-11',20,NULL),
                    ('px','F2','PR-X','W1','CONFIRMED','2026-12-11',80,NULL),
                    ('po','F1','PR-OLD','W1','CONFIRMED','2026-12-09',10,NULL);
                INSERT INTO purchase_receive_items VALUES ('pr',4,'kg',NULL);
                INSERT INTO internal_transfers VALUES
                    ('tr','TR-1','CONFIRMED','F1','F1','W1','W2','2026-12-11','2026-12-11',12,NULL),
                    ('partial','TR-PART','SHIPPED','F1','F1','W1','W2','2026-12-09',NULL,10,NULL);
                INSERT INTO internal_transfer_items VALUES (1,'tr',NULL,NULL,5,4,'盒',NULL),
                    (2,'partial',NULL,NULL,6,2,'kg',NULL);
                INSERT INTO warehouse_transfer_movements VALUES
                    ('F1','partial',2,'RECEIPT',NULL,NULL,'2026-12-10',2,'kg');
                INSERT INTO factory_stocktakes VALUES ('st','F1','ST-1','W1','APPLIED','2026-12-11','2026-12-10',NULL);
                INSERT INTO factory_stocktake_items VALUES ('st',1,'kg',NULL),('st',-2,'盒',NULL);
                INSERT INTO material_batches VALUES ('m','F1','W1','kg');
                INSERT INTO disposal_records VALUES (11,'F1',NULL,'m','APPROVED','2026-12-11',2,NULL);
                INSERT INTO finished_goods_batches VALUES ('fg','F1','W1','盒',NULL,'PENDING_INSPECTION');
                INSERT INTO finished_goods_inbound_ledger VALUES
                    (1,'F1','fg','FG','PRODUCTION_RECEIPT','PL-1',4,'盒','2026-12-11',NULL);
                INSERT INTO sales_delivery_records VALUES
                    ('sd','F1','SD-1','SHIPPED','2026-12-11',40,'SHIPMENT',NULL),
                    ('master','F1','NO-SHIP','SHIPPED','2026-12-11',40,'MASTER',NULL);
                INSERT INTO sales_delivery_items VALUES (1,'sd',NULL,NULL,3,'盒',NULL);
                INSERT INTO sales_delivery_item_batch_allocations VALUES ('F1','1','fg',3,'盒',NULL);
                """);
            var masked = fixture.query.documents("F1", null, date(11), date(11), 0, 50, false, false);
            assertThat(masked.showAmount()).isFalse();
            assertThat(masked.rows()).filteredOn(row -> "PRODUCTION_RECEIPT".equals(row.documentType()))
                    .singleElement().satisfies(row -> {
                        assertThat(row.status()).isEqualTo("RECEIVED");
                        assertThat(row.qualityStatuses()).containsExactly("PENDING_INSPECTION");
                    });
            assertThat(masked.rows()).filteredOn(row -> !"PRODUCTION_RECEIPT".equals(row.documentType()))
                    .allMatch(row -> row.qualityStatuses().isEmpty());
            assertThat(masked.rows()).hasSize(8).allMatch(row -> row.amount() == null);
            assertThat(masked.rows()).extracting(DocumentRow::documentType).contains(
                    "PURCHASE_RECEIPT", "TRANSFER", "STOCKTAKE", "DISPOSAL", "PRODUCTION_RECEIPT", "SALES_SHIPMENT");
            assertThat(masked.rows()).extracting(DocumentRow::documentNumber)
                    .doesNotContain("PR-X", "PR-OLD", "NO-SHIP");
            assertThat(masked.rows().stream().filter(row -> "TRANSFER".equals(row.documentType())))
                    .extracting(DocumentRow::direction, DocumentRow::warehouseName, DocumentRow::quantity)
                    .containsExactlyInAnyOrder(
                            org.assertj.core.groups.Tuple.tuple("OUT", "总仓", new BigDecimal("5")),
                            org.assertj.core.groups.Tuple.tuple("IN", "二仓", new BigDecimal("4")));
            var priced = fixture.query.documents("F1", "W1", date(11), date(11), 0, 50, true, true);
            assertThat(priced.showAmount()).isTrue();
            assertThat(priced.rows()).hasSize(7).allMatch(row -> "总仓".equals(row.warehouseName()));
            assertThat(priced.rows()).extracting(DocumentRow::amount).contains(new BigDecimal("20"), new BigDecimal("40"));
            var first = fixture.query.documents("F1", "W1", date(11), date(11), 0, 2, true, true);
            assertThat(first.rows()).isEqualTo(priced.rows().subList(0, 2));
            assertThat(first.hasNext()).isTrue();
            var second = fixture.query.documents("F1", "W1", date(11), date(11), 1, 2, true, true);
            assertThat(second.rows()).isEqualTo(priced.rows().subList(2, 4));
            var partial = fixture.query.documents("F1", "W2", date(10), date(10), 0, 50, false, false);
            assertThat(partial.rows()).singleElement().satisfies(row -> {
                assertThat(row.documentNumber()).isEqualTo("TR-PART");
                assertThat(row.direction()).isEqualTo("IN");
                assertThat(row.quantity()).isEqualByComparingTo("2");
            });
        }
    }

    private static LocalDate date(int day) {
        return LocalDate.of(2026, 12, day);
    }

    private static final class Fixture implements AutoCloseable {
        final SingleConnectionDataSource source = new SingleConnectionDataSource(
                DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL")),
                System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv("CRETAS_WORKFLOW_PG_PASSWORD"), true);
        final JdbcTemplate jdbc = new JdbcTemplate(source);
        final WarehouseDocumentQuery query = new WarehouseDocumentQuery(new NamedParameterJdbcTemplate(jdbc));

        Fixture() throws Exception {
            jdbc.execute(SCHEMA);
        }

        @Override
        public void close() {
            source.destroy();
        }
    }
}
