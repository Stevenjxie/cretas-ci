package com.cretas.aims.service.execution;

/**
 * B355-S1A: 把「服务端已验证的上传源 id」交给同一次正常识别 (AIIntentServiceImpl -> PythonIntentMatchRequest.uploadSource)。
 * 只在 SseStreamingService 的识别调用外层 try-with-resources 打开, 识别一结束就关; 客户端传来的任何字段都进不了这里。
 * 识别服务看到它就不读不写按原话缓存的识别结果 (缓存键不含上传源, 不能与不带上传源的请求共用)。
 */
public final class UploadRecognitionScope implements AutoCloseable {

    private static final ThreadLocal<Long> VERIFIED_UPLOAD = new ThreadLocal<>();
    private final Long previous;

    private UploadRecognitionScope(Long previous) {
        this.previous = previous;
    }

    public static UploadRecognitionScope open(Long verifiedUploadId) {
        Long previous = VERIFIED_UPLOAD.get();
        VERIFIED_UPLOAD.set(verifiedUploadId);
        return new UploadRecognitionScope(previous);
    }

    /** 当前线程上已验证的上传源 id; 没有 = null (旧行为)。 */
    public static Long current() {
        return VERIFIED_UPLOAD.get();
    }

    @Override
    public void close() {
        if (previous == null) {
            VERIFIED_UPLOAD.remove();
        } else {
            VERIFIED_UPLOAD.set(previous);
        }
    }
}
