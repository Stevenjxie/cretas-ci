package com.cretas.aims.config;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 生产 = OSIV + Hikari autoCommit=false: 拦截器(@RequireModule / @RequirePermission)先查库, 请求连接已处于 PG 事务中,
 * 之后 {@code @Transactional(isolation = ...)} 在 doBegin 里改隔离级别会抛
 * "Cannot change transaction isolation level in the middle of a transaction" -> 500。切片测试没有 OSIV, 照不出来。
 * 出过两次: #2051 过程抽检列表 (11-23), #2310 质检记录列表 searchInspections (11-28 LSMDEMO 500)。
 *
 * 本闸: 新增带隔离级别的事务方法必须登记到 {@link #KNOWN} 并写明「它不在 OSIV 请求线程上先查过库之后被调」的理由;
 * 登记清单只许删不许加 (除非附带 ProcessCheckOpenSessionPostgresContractTest 同形态的 PG 证明)。
 */
class TransactionIsolationUnderOsivGuardTest {

    /** 11-28 存量, 未逐一核实是否同样会 500 —— 后续单独核对, 核完确认安全或改掉后从这里删。 */
    private static final Set<String> KNOWN = Set.of(
            "ArApServiceImpl#getStatement",
            "WarehouseLayoutController#",
            "InventoryLedgerSnapshotServiceImpl#",
            "OutsourceOrderExport#",
            "PlanConcurrentReadinessService#",
            "OperatingReportCollector#",
            "ShortageAnalysisServiceImpl#",
            "SourceIndividualService#",
            "CostLaborImportService#",
            "CostLaborReviewService#");

    @Test
    void isolationLevelsAreOnlyDeclaredWhereRegistered() throws Exception {
        Set<String> found = new TreeSet<>();
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(".*")));
        var candidates = scanner.findCandidateComponents("com.cretas.aims");
        assertThat(candidates).as("INSTRUMENT DEAD: classpath scan found nothing").hasSizeGreaterThan(500);
        for (var bd : candidates) {
            Class<?> type;
            try { type = Class.forName(bd.getBeanClassName(), false, getClass().getClassLoader()); }
            catch (Throwable e) { continue; }
            Transactional onType = type.getAnnotation(Transactional.class);
            if (onType != null && onType.isolation() != Isolation.DEFAULT) found.add(type.getSimpleName() + "#<class>");
            Method[] methods;
            try { methods = type.getDeclaredMethods(); } catch (Throwable e) { continue; }
            for (Method m : methods) {
                Transactional t = m.getAnnotation(Transactional.class);
                if (t != null && t.isolation() != Isolation.DEFAULT) found.add(type.getSimpleName() + "#" + m.getName());
            }
        }
        assertThat(found).as("positive control: the registered stock is still visible to the scan")
                .anyMatch(s -> s.startsWith("PlanConcurrentReadinessService#"));
        assertThat(found).as("质检记录列表不得再指定隔离级别 (11-28 500)")
                .noneMatch(s -> s.startsWith("ProcessingServiceImpl#searchInspections"));
        Set<String> unregistered = new TreeSet<>();
        for (String s : found) {
            if (KNOWN.stream().noneMatch(k -> k.endsWith("#") ? s.startsWith(k) : s.equals(k))) unregistered.add(s);
        }
        assertThat(unregistered).as("新增带隔离级别的 @Transactional: 生产 OSIV+autoCommit=false 下请求线程上会 500, 见类注释")
                .isEmpty();
    }
}
