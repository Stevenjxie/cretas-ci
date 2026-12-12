package com.joolun.mall.service.impl;

import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Standalone mall service has no Python router. Keep other configured LLM endpoints usable. */
@Component
public class AliyunModelAccess {
    private final boolean enabled;

    public AliyunModelAccess(@Value("${cretas.ai.aliyun.enabled:}") Boolean override,
                             @Value("${LLM_ALIYUN_ENABLED:0}") String flag) {
        enabled = override != null ? override : "1".equals(flag);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void requireEnabled() {
        if (!enabled) {
            throw new Disabled();
        }
    }

    public void checkEndpoint(String url) {
        String endpoint = url.toLowerCase(Locale.ROOT);
        if (endpoint.contains("dashscope") || endpoint.contains("aliyuncs.com")
                || endpoint.contains("aliyun.com") || endpoint.contains("alibabacloud.com")) {
            requireEnabled();
        }
    }

    public static final class Disabled extends IllegalStateException {
        public Disabled() {
            super("此功能暂不可用，阿里云模型已关闭且没有本地替代模型。");
        }
    }
}
