package com.cretas.aims.ai.audit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一轮 AI 调用了哪些工具 (AI-LLM-TOOLS-P01-1130 L1 ①/④ 接口 + L2 审计落点)。
 *
 * <p>统一工具入口 {@link com.cretas.aims.ai.tool.gateway.ToolInvocationEntry} 每执行 (或拒绝) 一次工具就
 * {@link #record} 一行; 写 {@code ai_audit_logs} 的一方读 {@link #snapshot} 写进该行。
 *
 * <p>只有「轮次已开」的线程才记录: {@link AiTurnTraceCleanupFilter} 给每个 HTTP 请求开轮并在结束时清掉;
 * 定时任务等非请求线程没有轮, {@link #record} 是空操作, 不会在池化线程上累积到下一位用户的审计行。
 * 流式工作线程 (intent-sse / enterprise-sse) 经 {@link AiTurnContext#propagate} 带上提交方的这一轮,
 * 跑完在 finally 里还原, 所以同一条列表可能被多个线程写 (多意图并行子任务), 内部加锁。
 *
 * <p>状态取值见 {@code STATUS_*} 常量。{@code record/snapshot/clear/Entry} 签名与 L1 约定一致。
 */
public final class AiTurnToolTrace {

    public static final String STATUS_OK = "OK";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_REFUSED_WRITE = "REFUSED_WRITE_UNCONFIRMED";
    public static final String STATUS_REFUSED_PERMISSION = "REFUSED_PERMISSION";

    /** 一轮最多记录的行数 (防止长寿命轮次无限增长)。 */
    static final int MAX_ENTRIES = 256;

    private static final ThreadLocal<List<Entry>> CURRENT = new ThreadLocal<>();

    private AiTurnToolTrace() {
    }

    /** 一次工具调用: 工具名、耗时 (毫秒, 未执行的拒绝为 0, 不为负)、结果状态。 */
    public record Entry(String toolName, long durationMs, String status) {
    }

    /** 在本线程开一轮 (丢弃之前的); 没开轮时 {@link #record} 不记录 (见 AiTurnLlmUsage#beginTurn)。 */
    public static void beginTurn() {
        CURRENT.set(newList());
    }

    public static boolean active() {
        return CURRENT.get() != null;
    }

    public static void record(String toolName, long durationMs, String status) {
        List<Entry> entries = CURRENT.get();
        if (entries == null) {
            return;
        }
        synchronized (entries) {
            if (entries.size() >= MAX_ENTRIES) {
                return;
            }
            entries.add(new Entry(toolName, Math.max(0L, durationMs), status));
        }
    }

    /** 不可变副本, 按调用顺序; 本线程没开轮或自上次清理后没调用工具时为空。 */
    public static List<Entry> snapshot() {
        List<Entry> entries = CURRENT.get();
        if (entries == null) {
            return List.of();
        }
        synchronized (entries) {
            return List.copyOf(entries);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** 本线程当前这一轮的收集器 (没有轮时为 null), 给 {@link AiTurnContext} 带进工作线程。 */
    static List<Entry> currentTurn() {
        return CURRENT.get();
    }

    /** 把本线程换成给定的轮 (null = 无轮), 返回原来的, 供 finally 还原。 */
    static List<Entry> install(List<Entry> turn) {
        List<Entry> previous = CURRENT.get();
        if (turn == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(turn);
        }
        return previous;
    }

    private static List<Entry> newList() {
        return Collections.synchronizedList(new ArrayList<>());
    }
}
