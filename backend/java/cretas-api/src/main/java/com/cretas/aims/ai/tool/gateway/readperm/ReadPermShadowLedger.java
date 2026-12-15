package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 读权限影子记录 (进程内, 最近 {@link #CAPACITY} 条 + 总计数)。日志行 {@code AI_READ_PERM_SHADOW} 是持久出口,
 * 这里供探测/测试读数, 以及「判定确实跑了」的计数 ({@link #evaluations()}: 每次读工具判定必加 1)。
 */
public final class ReadPermShadowLedger {

    static final int CAPACITY = 500;

    private static final Deque<Event> EVENTS = new ArrayDeque<>();
    private static final AtomicLong EVALUATIONS = new AtomicLong();

    private ReadPermShadowLedger() {
    }

    public record Event(ToolInvocationEntry.Site site, String toolName, String factoryId, String role,
                        ReadPermModeResolver.Mode mode, ToolReadPermissionGate.Decision decision, String reason,
                        int count, List<String> fields) {
        public Event {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    static void evaluated() {
        EVALUATIONS.incrementAndGet();
    }

    public static long evaluations() {
        return EVALUATIONS.get();
    }

    static synchronized void record(Event event) {
        if (EVENTS.size() >= CAPACITY) {
            EVENTS.removeFirst();
        }
        EVENTS.addLast(event);
    }

    public static synchronized List<Event> recent() {
        return List.copyOf(EVENTS);
    }

    public static synchronized void reset() {
        EVENTS.clear();
        EVALUATIONS.set(0);
    }
}
