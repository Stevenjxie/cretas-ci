package com.cretas.aims.ai.client;

import com.cretas.aims.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Spring override takes precedence. Otherwise use Python's exact opt-in value. */
public final class AliyunModelAccess {
    public static final String VISION_DISABLED = "图片识别暂不可用，已停用云端模型，本地没有可用的视觉模型。";
    static final String ENABLED =
            "${cretas.ai.aliyun.enabled:#{'1'.equals(environment.getProperty('LLM_ALIYUN_ENABLED'))}}";

    private AliyunModelAccess() {}

    static void requireVision(boolean enabled) {
        if (!enabled) {
            throw new BusinessException(503, VISION_DISABLED)
                    .withCode("ALIYUN_DISABLED");
        }
    }

    /** Trust the machine-readable reason only. Never echo upstream media payloads. */
    public static boolean visionDisabledResponse(int status, String body, ObjectMapper mapper) {
        if (status != 503) {
            return false;
        }
        try {
            var json = mapper.readTree(body);
            return json != null && "provider_disabled".equals(json.path("data").path("reason").asText());
        } catch (JsonProcessingException ignored) {
            return false;
        }
    }

    static void requireEnabled(boolean enabled) {
        if (!enabled) {
            throw new BusinessException(503, "此功能暂不可用，阿里云模型已关闭，暂无本地替代。")
                    .withCode("ALIYUN_DISABLED");
        }
    }
}
