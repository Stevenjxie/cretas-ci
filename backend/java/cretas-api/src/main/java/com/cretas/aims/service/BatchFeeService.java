package com.cretas.aims.service;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

@Service
@RequiredArgsConstructor
public class BatchFeeService {
    private final JdbcTemplate db;

    public record Registration(@NotBlank @Size(max = 80) String feeNumber,
                               @NotNull @Positive @Digits(integer = 14, fraction = 2) BigDecimal amount,
                               @NotEmpty @Size(max = 200) List<@NotBlank @Size(max = 64) String> batchNumbers) {}
    public record Line(String batchNumber, String netKg, String allocated) {}
    public record Detail(String feeNumber, String amount, String status, List<Line> lines) {}
    private record Weight(String number, BigDecimal kg) {}

    @Transactional
    public void register(String factory, Registration input) {
        String number = input.feeNumber().strip();
        var batches = input.batchNumbers().stream().map(String::strip).distinct().sorted().toList();
        if (batches.size() != input.batchNumbers().size()) throw new BusinessException(400, TradeErrorCode.DUPLICATE_BATCH.name());
        if (db.update("""
                INSERT INTO batch_fee_documents(factory_id, fee_number, amount)
                VALUES (?, ?, ?) ON CONFLICT DO NOTHING
                """, factory, number, input.amount()) != 1) {
            throw new BusinessException(409, TradeErrorCode.FEE_CONFLICT.name())
                    .withHint(ErrorMessages.text("trade.feeDuplicateHint"));
        }
        for (String batch : batches) {
            if (db.update("""
                    INSERT INTO batch_fee_lines(factory_id, fee_number, batch_id)
                    SELECT factory_id, ?, id FROM material_batches
                    WHERE factory_id = ? AND batch_number = ? AND deleted_at IS NULL
                    """, number, factory, batch) != 1) throw new BusinessException(400, TradeErrorCode.BATCH_NOT_FOUND.name());
        }
    }

    @Transactional(readOnly = true)
    public List<String> numbers(String factory) {
        return db.queryForList("""
                SELECT fee_number FROM batch_fee_documents WHERE factory_id = ?
                ORDER BY registered_at DESC, fee_number
                """, String.class, factory);
    }

    // Each confirmed receipt item creates one batch. Never use remaining inventory,
    // planned weights or nominal package conversions as measured net mass.
    @Transactional(readOnly = true)
    public Detail detail(String factory, String number, boolean mask) {
        var amounts = db.queryForList("""
                SELECT amount FROM batch_fee_documents WHERE factory_id = ? AND fee_number = ?
                """, BigDecimal.class, factory, number);
        if (amounts.isEmpty()) throw new BusinessException(404, TradeErrorCode.FEE_NOT_FOUND.name());
        var weights = db.query("""
                SELECT b.batch_number, CASE WHEN count(r.id) = 1 THEN
                    max(CASE lower(trim(i.unit))
                        WHEN 'kg' THEN i.received_quantity
                        WHEN '公斤' THEN i.received_quantity
                        WHEN '千克' THEN i.received_quantity
                        WHEN 'g' THEN i.received_quantity / 1000
                        WHEN '克' THEN i.received_quantity / 1000
                        WHEN '斤' THEN i.received_quantity / 2
                    END) FILTER (WHERE r.id IS NOT NULL) END AS net_kg
                FROM batch_fee_lines l
                LEFT JOIN material_batches b ON b.id = l.batch_id AND b.factory_id = l.factory_id
                    AND b.deleted_at IS NULL
                LEFT JOIN purchase_receive_items i ON i.material_batch_id = b.id AND i.deleted_at IS NULL
                LEFT JOIN purchase_receive_records r ON r.id = i.receive_record_id AND r.factory_id = l.factory_id
                    AND r.status = 'CONFIRMED' AND r.deleted_at IS NULL
                WHERE l.factory_id = ? AND l.fee_number = ?
                GROUP BY l.batch_id, b.batch_number ORDER BY net_kg DESC NULLS LAST, l.batch_id
                """, (rs, row) -> new Weight(rs.getString(1), rs.getBigDecimal(2)), factory, number);
        BigDecimal fee = amounts.getFirst();
        boolean valid = !weights.isEmpty() && weights.stream().allMatch(w -> w.kg() != null && w.kg().signum() > 0);
        var shares = valid && !mask ? allocate(fee, weights) : List.<BigDecimal>of();
        var lines = new ArrayList<Line>();
        for (int index = 0; index < weights.size(); index++) {
            var w = weights.get(index);
            lines.add(new Line(w.number(), w.kg() == null ? null : w.kg().stripTrailingZeros().toPlainString(),
                    shares.isEmpty() ? null : shares.get(index).toPlainString()));
        }
        return new Detail(number, mask ? null : fee.toPlainString(), valid ? "ALLOCATED" : "CANNOT_ALLOCATE", lines);
    }

    private List<BigDecimal> allocate(BigDecimal fee, List<Weight> weights) {
        BigDecimal total = weights.stream().map(Weight::kg).reduce(BigDecimal.ZERO, BigDecimal::add);
        var result = new ArrayList<BigDecimal>();
        // Exact integer cents, then one cent per largest remainder. Stable sort
        // breaks ties by descending net mass and then batch ID (query order).
        record Remainder(int index, BigDecimal value) {}
        var remainders = new ArrayList<Remainder>();
        BigDecimal remaining = fee.movePointRight(2);
        for (var weight : weights) {
            var parts = fee.multiply(weight.kg()).movePointRight(2).divideAndRemainder(total);
            remainders.add(new Remainder(result.size(), parts[1]));
            result.add(parts[0].movePointLeft(2).setScale(2));
            remaining = remaining.subtract(parts[0]);
        }
        remainders.sort(Comparator.comparing(Remainder::value).reversed());
        for (var remainder : remainders.subList(0, remaining.intValueExact())) {
            int index = remainder.index();
            result.set(index, result.get(index).add(new BigDecimal("0.01")));
        }
        return result;
    }
}
