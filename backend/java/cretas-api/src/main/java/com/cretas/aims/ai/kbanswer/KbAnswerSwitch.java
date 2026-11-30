package com.cretas.aims.ai.kbanswer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code ai.llm-path.kb = off|shadow|on}, 按工厂、按入口, 热更新 (不发版)。
 *
 * <p>全局默认来自属性 {@code ai.llm-path.kb} (缺省 off: 影子让路未在真实 27B 实测前不默认开, 按工厂在配置文件里开 shadow)。覆盖写在 JSON 文件
 * ({@code ai.llm-path.config-file}), 每次取值时看文件修改时间, 变了才重读:
 * <pre>{"kb": {"default": "shadow",
 *            "factories": {"F006": {"default": "on", "execute": "off"}}}}</pre>
 * 优先级: 工厂+入口 &gt; 工厂 default &gt; kb.default &gt; 属性。入口名: {@code stream} (流式) / {@code execute} (普通)。
 * 文件解析失败时保持上一份好配置 (首次就失败则用属性默认), 并告警一次; 文件被删则回到属性默认。
 */
@Component
public class KbAnswerSwitch {
    private static final Logger log = LoggerFactory.getLogger(KbAnswerSwitch.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final KbAnswerMode propertyDefault;
    private final Path file;
    private long loadedMtime = Long.MIN_VALUE;
    private JsonNode kbNode = null;

    @Autowired
    public KbAnswerSwitch(@Value("${ai.llm-path.kb:off}") String property,
                          @Value("${ai.llm-path.config-file:}") String configFile) {
        this.propertyDefault = KbAnswerMode.parse(property, KbAnswerMode.OFF);
        this.file = configFile == null || configFile.isBlank() ? null : Path.of(configFile);
    }

    public KbAnswerMode mode(String factoryId, String entry) {
        JsonNode kb = current();
        KbAnswerMode result = propertyDefault;
        if (kb != null) {
            result = KbAnswerMode.parse(kb.path("default").asText(null), result);
            JsonNode factory = kb.path("factories").path(factoryId == null ? "" : factoryId);
            result = KbAnswerMode.parse(factory.path("default").asText(null), result);
            result = KbAnswerMode.parse(factory.path(entry).asText(null), result);
        }
        return result;
    }

    private synchronized JsonNode current() {
        if (file == null) return null;
        long mtime = -1L;
        try {
            mtime = Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : -1L;
            if (mtime != loadedMtime) {
                kbNode = mtime < 0 ? null : mapper.readTree(Files.readString(file)).path("kb");
                loadedMtime = mtime;
            }
        } catch (IOException | RuntimeException e) {
            log.warn("ai.llm-path.kb config unreadable, keeping previous: {}", e.getClass().getSimpleName());
            loadedMtime = mtime; // 同一份坏文件不重复解析刷屏; 文件再改 mtime 变了才重试
        }
        return kbNode;
    }
}
