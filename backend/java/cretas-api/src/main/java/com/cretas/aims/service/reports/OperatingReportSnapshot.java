package com.cretas.aims.service.reports;

import java.math.BigDecimal;
import java.util.List;

/** Versioned, query-derived payload stored in the existing analysis_text column. */
public record OperatingReportSnapshot(
        String schema, Status status, String reportType, String periodStart, String periodEnd,
        String fetchedAt, List<SourceReceipt> sources, List<Section> sections,
        List<Insight> insights, Failure failure, AuditReceipt audit,
        /* Model conclusions that failed a check and were left out; absent when none (and in older reports). */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Integer omittedConclusions) {
    public OperatingReportSnapshot(String schema, Status status, String reportType, String periodStart, String periodEnd,
                                   String fetchedAt, List<SourceReceipt> sources, List<Section> sections,
                                   List<Insight> insights, Failure failure) {
        this(schema,status,reportType,periodStart,periodEnd,fetchedAt,sources,sections,insights,failure,null);
    }
    public OperatingReportSnapshot(String schema, Status status, String reportType, String periodStart, String periodEnd,
                                   String fetchedAt, List<SourceReceipt> sources, List<Section> sections,
                                   List<Insight> insights, Failure failure, AuditReceipt audit) {
        this(schema,status,reportType,periodStart,periodEnd,fetchedAt,sources,sections,insights,failure,audit,null);
    }
    public OperatingReportSnapshot withAudit(AuditReceipt receipt) {
        return new OperatingReportSnapshot(schema,status,reportType,periodStart,periodEnd,fetchedAt,sources,sections,insights,failure,receipt,omittedConclusions);
    }
    OperatingReportSnapshot withSections(List<Section> selected) {
        return new OperatingReportSnapshot(schema,status,reportType,periodStart,periodEnd,fetchedAt,sources,selected,insights,failure,audit,omittedConclusions);
    }
    public OperatingReportSnapshot withInsights(List<Insight> selection) {
        return new OperatingReportSnapshot(schema,status,reportType,periodStart,periodEnd,fetchedAt,sources,sections,selection,failure,audit,omittedConclusions);
    }
    OperatingReportSnapshot withOmittedConclusions(int count) {
        return new OperatingReportSnapshot(schema,status,reportType,periodStart,periodEnd,fetchedAt,sources,sections,insights,failure,audit,count > 0 ? count : null);
    }
    public record AuditReceipt(String principalType,String principalId,String factoryId,String runId,
                               String correlationId,String purpose,String scopedCapability,String outcome) { }
    public static final String SCHEMA = "CRETAS_OPERATING_REPORT_V1";
    public enum Status { SUCCESS, FAILED }
    public enum Failure {
        SOURCE_UNAVAILABLE("经营数据查询失败，请稍后重试或联系管理员检查数据服务。"),
        MODEL_BUSY("AI 正忙，请稍后再试"),
        MODEL_UNAVAILABLE("AI 解读生成失败，请稍后重试。"),
        MODEL_OUTPUT_INVALID("AI 解读未通过结构和指标引用校验，请重新生成。"),
        INVALID_SNAPSHOT("报告内容无法解析，请重新生成。"),
        GENERATION_FAILED("经营报告生成失败，请稍后重试。");
        private final String reason;
        Failure(String reason) { this.reason = reason; }
        public String reason() { return reason; }
    }
    public enum InsightKind { MISSING_VALUE, INCOMPLETE_COVERAGE, REVIEW_RECORDED_VALUE, NARRATIVE }
    public enum Action { VERIFY_COST, VERIFY_ADDRESS, VERIFY_SALESPERSON, FOLLOW_UP_COLLECTION, REVIEW_PROFIT, REVIEW_INVENTORY, REVIEW_SALES }
    /**
     * kind=NARRATIVE: 模型写的自由业务结论 {@code text}, 数字只能用 {@code {{指标id}}} 占位, 读取时由服务按真实指标值替换;
     * {@code refs} 是正文引用的指标 id。其余 kind 是旧版「指标 x 动作」枚举 (历史快照仍按它渲染)。
     */
    public record Insight(InsightKind kind, String metricId, Action action, String text, List<String> refs) {
        public Insight(InsightKind kind, String metricId, Action action) { this(kind, metricId, action, null, null); }
    }
    public record SourceReceipt(String endpoint, String fetchedAt, String basis) { }
    public record Section(String id, String title, boolean priceSensitive, String basis, List<Metric> metrics) { }
    /**
     * previousValue: 上一期间同口径值 (取数时已查到才有; 没查到就是 null, 不编造)。
     * detail: 这个数字背后的逐条记录从哪查 —— 同一取数接口 + 同一参数, 前端用它下钻到记录明细。
     * 旧快照没有这两个字段, 解码为 null。
     */
    public record Metric(String id, String label, BigDecimal value, String unit,
                         String missingReason, BigDecimal coverage, String sourcePath,
                         BigDecimal previousValue, DetailRef detail) {
        public Metric(String id, String label, BigDecimal value, String unit,
                      String missingReason, BigDecimal coverage, String sourcePath) {
            this(id, label, value, unit, missingReason, coverage, sourcePath, null, null);
        }
        public Metric withPrevious(BigDecimal previous) {
            return new Metric(id, label, value, unit, missingReason, coverage, sourcePath, previous, detail);
        }
        public Metric withDetail(DetailRef ref) {
            return new Metric(id, label, value, unit, missingReason, coverage, sourcePath, previousValue, ref);
        }
    }
    /** 明细下钻引用: endpoint 与 SourceReceipt.endpoint 同名, params 是取数时用的同一组参数。 */
    public record DetailRef(String endpoint, java.util.Map<String, String> params) { }
}
