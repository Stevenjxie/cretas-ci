package com.cretas.aims.service.execution;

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
import java.util.Locale;

/**
 * 读工具新路径 (大模型 + 工具调用) 的开关: {@code ai.llm-path.read-tools = off|on}, 按工厂、按入口, 热更新 (不发版)。
 *
 * <p>全局默认来自属性 {@code ai.llm-path.read-tools} (缺省 off)。覆盖写在与知识库新路径同一个 JSON 文件
 * ({@code ai.llm-path.config-file}) 的 {@code read_tools} 节点, 每次取值看文件修改时间, 变了才重读:
 * <pre>{"read_tools": {"default": "off", "slot": "chat", "timeout_ms": 8000,
 *                    "factories": {"F006": {"default": "on", "execute": "off"}}}}</pre>
 * 优先级: 工厂+入口 &gt; 工厂 default &gt; read_tools.default &gt; 属性。入口名: {@code stream} / {@code execute}。
 * 认不出的值一律按 off (回旧意图管线)。文件解析失败保持上一份好配置 (首次就失败用属性默认); 文件被删回到属性默认。
 *
 * <p>模型不写死: {@code slot} 交给 Python llm_router 按槽位选模型链 (链本身由 Python 侧配置, 含禁用名单);
 * 属性 {@code ai.llm-path.read-tools-slot} / 文件 {@code read_tools.slot} 可改。
 */
@Component
public class ReadToolPathSwitch {
    private static final Logger log = LoggerFactory.getLogger(ReadToolPathSwitch.class);

    static final String DEFAULT_SLOT = "chat";
    static final long DEFAULT_TIMEOUT_MS = 8000L;
    static final long MAX_TIMEOUT_MS = 30000L;

    private final ObjectMapper mapper = new ObjectMapper();
    private final boolean propertyOn;
    private final String propertySlot;
    private final long propertyTimeoutMs;
    private final Path file;
    private long loadedMtime = Long.MIN_VALUE;
    private JsonNode node = null;

    @Autowired
    public ReadToolPathSwitch(@Value("${ai.llm-path.read-tools:off}") String property,
                              @Value("${ai.llm-path.read-tools-slot:chat}") String slot,
                              @Value("${ai.llm-path.read-tools-timeout-ms:8000}") long timeoutMs,
                              @Value("${ai.llm-path.config-file:}") String configFile) {
        this.propertyOn = parse(property, false);
        this.propertySlot = slot == null || slot.isBlank() ? DEFAULT_SLOT : slot.trim();
        this.propertyTimeoutMs = clampTimeout(timeoutMs);
        this.file = configFile == null || configFile.isBlank() ? null : Path.of(configFile);
    }

    /** 这家工厂、这个入口是否走新路径。 */
    public boolean enabled(String factoryId, String entry) {
        JsonNode root = current();
        boolean result = propertyOn;
        if (root != null) {
            result = parse(root.path("default").asText(null), result);
            JsonNode factory = root.path("factories").path(factoryId == null ? "" : factoryId);
            result = parse(factory.path("default").asText(null), result);
            result = parse(factory.path(entry == null ? "" : entry).asText(null), result);
        }
        return result;
    }

    /** 交给 llm_router 的槽位名 (决定用哪条模型链)。 */
    public String slot() {
        JsonNode root = current();
        String configured = root == null ? null : root.path("slot").asText(null);
        return configured == null || configured.isBlank() ? propertySlot : configured.trim();
    }

    /** 等模型选工具的最长时间; 超时按失败回旧管线。 */
    public long timeoutMs() {
        JsonNode root = current();
        return root != null && root.path("timeout_ms").canConvertToLong()
                ? clampTimeout(root.path("timeout_ms").asLong()) : propertyTimeoutMs;
    }

    /** 空 = 沿用上一级; 只有 "on" 是开, 其余 (含认不出的值) 都是关。 */
    static boolean parse(String raw, boolean fallbackWhenBlank) {
        if (raw == null || raw.isBlank()) return fallbackWhenBlank;
        return "on".equals(raw.trim().toLowerCase(Locale.ROOT));
    }

    private static long clampTimeout(long value) {
        return value <= 0 ? DEFAULT_TIMEOUT_MS : Math.min(value, MAX_TIMEOUT_MS);
    }

    private synchronized JsonNode current() {
        if (file == null) return null;
        long mtime = -1L;
        try {
            mtime = Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : -1L;
            if (mtime != loadedMtime) {
                JsonNode loaded = mtime < 0 ? null : mapper.readTree(Files.readString(file)).path("read_tools");
                node = loaded == null || loaded.isMissingNode() ? null : loaded;
                loadedMtime = mtime;
            }
        } catch (IOException | RuntimeException e) {
            log.warn("ai.llm-path.read-tools config unreadable, keeping previous: {}", e.getClass().getSimpleName());
            loadedMtime = mtime;
        }
        return node;
    }
}
