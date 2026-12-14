package com.cretas.aims.service.finance;

import com.cretas.aims.repository.finance.ArApTransactionRepository;
import java.math.BigDecimal;
import java.time.Instant;

/** Read only after whole-factory AR/AP access has been established. */
public record CurrentReceivable(String status, BigDecimal amount, String asOf) {
    public static CurrentReceivable read(ArApTransactionRepository ledger, String factoryId) {
        try {
            BigDecimal net = ledger.currentReceivableOrNull(factoryId);
            return new CurrentReceivable(net == null ? "EMPTY" : "OK", net, Instant.now().toString());
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(CurrentReceivable.class)
                    .warn("AR ledger unavailable for {} ({})", factoryId, failure.getClass().getSimpleName());
            return new CurrentReceivable("UNAVAILABLE", null, null);
        }
    }
}
