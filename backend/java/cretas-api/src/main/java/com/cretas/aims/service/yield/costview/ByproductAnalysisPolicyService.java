package com.cretas.aims.service.yield.costview;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class ByproductAnalysisPolicyService {
    public enum Mode { NONE, WEIGHT, FIXED_RATIO }

    public record Policy(long version, OffsetDateTime effectiveAt, Mode mode, BigDecimal mainSharePct) {}

    public record Update(Long expectedVersion, String mode, BigDecimal mainSharePct) {}

    static final Policy DEFAULT = new Policy(0, null, Mode.NONE, null);
    private static final BigDecimal ONE_HUNDRED = BigDecimal.valueOf(100);
    private static final String SELECT = """
            SELECT version, effective_at, mode, main_share_pct
            FROM factory_byproduct_analysis_policy WHERE factory_id = ?
            """;

    private final JdbcTemplate jdbc;

    public List<Policy> history(String factoryId) {
        List<Policy> versions = new ArrayList<>(jdbc.query(SELECT + "ORDER BY version DESC",
                ByproductAnalysisPolicyService::map, factoryId));
        versions.add(DEFAULT);
        return versions;
    }

    public Policy resolve(String factoryId, Long version) {
        if (version == null) {
            return jdbc.query(SELECT + "ORDER BY version DESC LIMIT 1",
                    ByproductAnalysisPolicyService::map, factoryId).stream().findFirst().orElse(DEFAULT);
        }
        if (version == 0) return DEFAULT;
        return jdbc.query(SELECT + "AND version = ?", ByproductAnalysisPolicyService::map, factoryId, version)
                .stream().findFirst().orElseThrow(() -> new BusinessException(404,
                        ErrorMessages.text("byproductAnalysis.versionNotFound")));
    }

    @Transactional("primaryTransactionManager")
    public Policy save(String factoryId, Update update) {
        Mode mode = validate(update);
        BigDecimal share = update.mainSharePct() == null ? null : update.mainSharePct().setScale(2);
        // Serialize changes to this factory, including the first change from version zero.
        if (jdbc.queryForList("SELECT id FROM factories WHERE id = ? FOR UPDATE", String.class, factoryId).isEmpty()) {
            throw new BusinessException(404, ErrorMessages.text("byproductAnalysis.versionNotFound"));
        }
        Policy current = resolve(factoryId, null);
        if (current.version() != update.expectedVersion()) {
            throw new BusinessException(409, ErrorMessages.text("byproductAnalysis.stale"))
                    .withHint(ErrorMessages.text("byproductAnalysis.stale.hint"));
        }
        if (mode == current.mode() && Objects.equals(share, current.mainSharePct())) return current;
        return jdbc.queryForObject("""
                INSERT INTO factory_byproduct_analysis_policy (factory_id, version, effective_at, mode, main_share_pct)
                VALUES (?, ?, clock_timestamp(), ?, ?)
                RETURNING version, effective_at, mode, main_share_pct
                """, ByproductAnalysisPolicyService::map, factoryId, current.version() + 1, mode.name(), share);
    }

    private static Mode validate(Update update) {
        if (update == null || update.expectedVersion() == null || update.expectedVersion() < 0
                || update.mode() == null) throw invalid();
        Mode mode;
        try {
            mode = Mode.valueOf(update.mode());
        } catch (IllegalArgumentException ex) {
            throw invalid();
        }
        BigDecimal share = update.mainSharePct();
        if (mode == Mode.FIXED_RATIO) {
            if (share == null || share.signum() <= 0 || share.compareTo(ONE_HUNDRED) > 0
                    || share.stripTrailingZeros().scale() > 2) throw invalid();
        } else if (share != null) {
            throw invalid();
        }
        return mode;
    }

    private static BusinessException invalid() {
        return new BusinessException(400, ErrorMessages.text("byproductAnalysis.invalid"))
                .withHint(ErrorMessages.text("byproductAnalysis.invalid.hint"));
    }

    private static Policy map(ResultSet rs, int rowNum) throws SQLException {
        return new Policy(rs.getLong("version"), rs.getObject("effective_at", OffsetDateTime.class),
                Mode.valueOf(rs.getString("mode")), rs.getBigDecimal("main_share_pct"));
    }
}
