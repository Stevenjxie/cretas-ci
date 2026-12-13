package com.cretas.aims.dto.finance;

import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.entity.enums.PayablePaymentStatus;
import com.cretas.aims.security.PriceSensitive;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Keeps existing finance JSON keys while exposing monetary fields to response masking. */
public final class ArApQueryResponses {
    private ArApQueryResponses() { }

    /** Keep the normal page shape, including an explanation even on an empty page. */
    public static final class MaskedPage<T> extends com.cretas.aims.dto.common.PageResponse<T> {
        public String getArApAmountNotice() {
            return com.cretas.aims.security.ArApAmountAccess.deniedMessage();
        }
    }

    @Data
    public static class ReceivableItem {
        private String id;
        private String transactionNumber;
        private String counterpartyId;
        private String counterpartyName;
        private String salesOrderId;
        private LocalDate transactionDate;
        private LocalDate dueDate;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal amount;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal settledAmount;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal outstandingAmount;
        private PayablePaymentStatus paymentStatus;
        private Boolean overdue;
        private Long overdueDays;
    }

    @Data
    public static class Overview {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Boolean scopeApplied;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String scopeLabel;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal totalReceivable;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal totalPayable;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal netPosition;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal overdueReceivable;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal overduePayable;
        private Long overdueARCount;
        private Long overdueAPCount;
        private Long payableCount;
        private Long receivableCount;
        private Long monthlyTransactionCount;
        private Long customerCount;
        private Long supplierCount;
        private List<TransactionTypeStat> transactionsByType;
        /** 挂账净额为负的客户合计 (预收), 已在 totalReceivable 中抵减。 */
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal customerPrepayments;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String arApAmountNotice;
        /** 未删除的挂账单据条数; 0 = 本厂尚未生成挂账单据 (区别于「余额为 0」)。 */
        private Long ledgerEntryCount;
        private Boolean hasLedgerEntries;
    }

    @Data
    public static class TransactionTypeStat {
        private String type;
        private Long count;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal amount;
    }

    @Data
    public static class Aging {
        private String counterpartyId;
        private String counterpartyName;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal current;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal days1_30;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal days31_60;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal days61_90;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal days91_120;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal days120plus;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal total;
        /** 金额按权限被遮盖时的提示 (B646: 平台账号跨厂); 可见时不下发。 */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String arApAmountNotice;
    }

    @Data
    public static class Statement {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String arApAmountNotice;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Boolean scopeApplied;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String scopeLabel;
        private String counterpartyId;
        private String counterpartyType;
        private String startDate;
        private String endDate;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal openingBalance;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal periodDebit;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal periodCredit;
        @PriceSensitive(permission = PriceSensitive.AR_AP_FINANCE) private BigDecimal closingBalance;
        private Long transactionCount;
        private List<ArApTransaction> transactions;
    }
}
