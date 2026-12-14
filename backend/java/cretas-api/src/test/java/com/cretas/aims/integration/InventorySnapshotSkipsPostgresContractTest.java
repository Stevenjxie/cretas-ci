package com.cretas.aims.integration;

import com.cretas.aims.service.finance.InventorySnapshotSkipQuery;
import com.cretas.aims.service.finance.InventorySnapshotSkipQuery.Skip;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class InventorySnapshotSkipsPostgresContractTest {
    private SingleConnectionDataSource db;
    private JdbcTemplate jdbc;
    private InventorySnapshotSkipQuery query;

    @BeforeEach
    void setUp() {
        db = new SingleConnectionDataSource(
                DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL")),
                System.getenv("CRETAS_WORKFLOW_PG_USER"), System.getenv("CRETAS_WORKFLOW_PG_PASSWORD"), true);
        jdbc = new JdbcTemplate(db);
        query = new InventorySnapshotSkipQuery(jdbc);
        jdbc.execute("CREATE TEMP TABLE accounting_periods(id text, factory_id text, year int, month int, status text, deleted_at timestamp)");
        jdbc.execute("CREATE TEMP TABLE operation_logs(id serial, factory_id text, module text, entity_type text, entity_id text, "
                + "action text, success boolean, deleted_at timestamp, created_at timestamp default now(), new_value jsonb)");
        jdbc.execute("CREATE TEMP TABLE inventory_ledger_snapshots(factory_id text, accounting_period_id text, "
                + "material_type_id text, snapshot_type text, deleted_at timestamp)");
        jdbc.update("INSERT INTO accounting_periods VALUES ('P','A',2026,1,'CLOSED',null)");
        audit("P", "CREATE", "M");
    }

    @AfterEach
    void tearDown() {
        db.destroy();
    }

    private void audit(String entity, String action, String material) {
        jdbc.update("INSERT INTO operation_logs(factory_id,module,entity_type,entity_id,action,success,new_value) "
                + "VALUES ('A','FINANCE','AccountingPeriod',?,?,true,jsonb_build_object('skippedMaterials',"
                + "jsonb_build_object(?::text,'NEGATIVE_OWN_STOCK')))", entity, action + "_INVENTORY_SNAPSHOTS", material);
    }

    @Test
    void latestSuccessfulRegenerationCanClearAllSkips() {
        assertThat(query.list("A")).containsExactly(new Skip("P", "M", "NEGATIVE_OWN_STOCK"));
        audit("P", "REGENERATE", "N");
        jdbc.update("UPDATE operation_logs SET created_at='2026-01-01', new_value=CASE WHEN id=2 "
                + "THEN jsonb_build_object('skippedMaterials','{}'::jsonb) ELSE new_value END");
        assertThat(query.list("A")).isEmpty();
    }

    @Test
    void onlyLiveMatchingPeriodCloseBackfillRemovesMaterial() {
        jdbc.update("INSERT INTO inventory_ledger_snapshots VALUES ('B','P','M','PERIOD_CLOSE',null),"
                + "('A','P','M','PERIOD_CLOSE',now()),('A','P','M','DAY',null),('A','P','X','PERIOD_CLOSE',null)");
        assertThat(query.list("A")).hasSize(1);
        jdbc.update("INSERT INTO inventory_ledger_snapshots VALUES ('A','P','M','PERIOD_CLOSE',null)");
        assertThat(query.list("A")).isEmpty();
    }

    @Test
    void longIdUsesAuditHashAndUnknownReasonIsRedacted() {
        String id = "x".repeat(101);
        jdbc.update("UPDATE accounting_periods SET id=?", id);
        jdbc.update("UPDATE operation_logs SET entity_id=?, new_value=jsonb_build_object('skippedMaterials',"
                + "jsonb_build_object('M','private details'))", "sha256:c675a2e604b0cd1229c036e3ce0c87422980a245e295bbc605a507a2299752db");
        assertThat(query.list("A")).containsExactly(new Skip(id, "M", "UNKNOWN"));
    }

    @Test
    void ignoreForeignFailedAndDeletedAuditsAndNonClosedPeriods() {
        audit("P", "REGENERATE", "foreign");
        audit("P", "REGENERATE", "failed");
        audit("P", "REGENERATE", "deleted");
        jdbc.update("UPDATE operation_logs SET factory_id='B' WHERE id=2");
        jdbc.update("UPDATE operation_logs SET success=false WHERE id=3");
        jdbc.update("UPDATE operation_logs SET deleted_at=now() WHERE id=4");
        assertThat(query.list("A")).containsExactly(new Skip("P", "M", "NEGATIVE_OWN_STOCK"));
        jdbc.update("UPDATE accounting_periods SET status='OPEN'");
        assertThat(query.list("A")).isEmpty();
        jdbc.update("UPDATE accounting_periods SET status='CLOSED', factory_id='B'");
        assertThat(query.list("A")).isEmpty();
    }
}
