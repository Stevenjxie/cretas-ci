package com.cretas.aims.service.execution;

/**
 * WEIMEI-ASK-1212 r2: 只有流式管线 (/execute 与 /execute/stream 共用的 {@link SseStreamingService}) 能把
 * 「一句话几项只读数据」逐项执行并合成回答 ({@link MultiReadAnswerService})。识别请求带不带
 * {@code multiReadCapable} 只看这个作用域: 只在 SseStreamingService 的识别调用外层 try-with-resources 打开,
 * 识别一结束就关。其它识别调用方 (公开演示、配置诊断、企业服务、GRAPE、技能路由、测试工具) 不在作用域内,
 * 永远拿不到多项只读结果。客户端传来的任何字段都进不了这里。
 */
public final class MultiReadRecognitionScope implements AutoCloseable {

    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();
    private final Boolean previous;

    private MultiReadRecognitionScope(Boolean previous) {
        this.previous = previous;
    }

    public static MultiReadRecognitionScope open() {
        Boolean previous = ACTIVE.get();
        ACTIVE.set(Boolean.TRUE);
        return new MultiReadRecognitionScope(previous);
    }

    /** 当前线程这次识别是否来自流式管线 (能合成多项只读回答)。 */
    public static boolean active() {
        return Boolean.TRUE.equals(ACTIVE.get());
    }

    @Override
    public void close() {
        if (previous == null) {
            ACTIVE.remove();
        } else {
            ACTIVE.set(previous);
        }
    }
}
