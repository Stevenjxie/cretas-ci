package com.cretas.aims.ai.client;

import com.cretas.aims.exception.BusinessException;

/** Spring override takes precedence. Otherwise use Python's exact opt-in value. */
final class AliyunModelAccess {
    static final String ENABLED =
            "${cretas.ai.aliyun.enabled:#{'1'.equals(environment.getProperty('LLM_ALIYUN_ENABLED'))}}";

    private AliyunModelAccess() {}

    static void requireEnabled(boolean enabled) {
        if (!enabled) {
            throw new BusinessException(503, "此功能暂不可用，阿里云模型已关闭，暂无本地替代。")
                    .withCode("ALIYUN_DISABLED");
        }
    }
}
