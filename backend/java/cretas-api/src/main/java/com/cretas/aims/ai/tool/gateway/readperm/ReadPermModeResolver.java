package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code ai.tool.read-perm.mode = off|shadow|enforce} (默认 shadow)。
 *
 * <p>全局值每次从 {@link Environment} 读 (配置源刷新即生效); 按工厂覆盖读
 * {@code factory_feature_config} 中 {@code module_id = ai_read_perm} 的行 ({@code config.mode}),
 * 30 秒缓存, 改行即热更新, 不发版。值认不出 → 按全局值; 全局值认不出 → shadow (只记录, 不改返回)。
 */
@Slf4j
@Component
public class ReadPermModeResolver {

    public static final String PROPERTY = "ai.tool.read-perm.mode";
    public static final String FACTORY_MODULE_ID = "ai_read_perm";
    static final long CACHE_MILLIS = 30_000L;

    public enum Mode { OFF, SHADOW, ENFORCE }

    private record Cached(Optional<Mode> mode, long loadedAt) {
    }

    private final Environment environment;
    private final FactoryFeatureConfigRepository features;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ReadPermModeResolver(Environment environment, FactoryFeatureConfigRepository features) {
        this(environment, features, Clock.systemUTC());
    }

    ReadPermModeResolver(Environment environment, FactoryFeatureConfigRepository features, Clock clock) {
        this.environment = environment;
        this.features = features;
        this.clock = clock;
    }

    public Mode mode(String factoryId) {
        Mode global = parse(environment == null ? null : environment.getProperty(PROPERTY)).orElse(Mode.SHADOW);
        if (factoryId == null || factoryId.isBlank() || features == null) {
            return global;
        }
        long now = clock.millis();
        Cached cached = cache.get(factoryId);
        if (cached == null || now - cached.loadedAt() >= CACHE_MILLIS) {
            cached = new Cached(loadFactoryOverride(factoryId), now);
            cache.put(factoryId, cached);
        }
        return cached.mode().orElse(global);
    }

    private Optional<Mode> loadFactoryOverride(String factoryId) {
        try {
            return features.findByFactoryIdAndModuleIdAndDeletedAtIsNull(factoryId, FACTORY_MODULE_ID)
                    .filter(row -> !Boolean.FALSE.equals(row.getEnabled()))
                    .map(FactoryFeatureConfig::getConfig)
                    .map(config -> config.get("mode"))
                    .flatMap(value -> parse(value == null ? null : value.toString()));
        } catch (RuntimeException failure) {
            log.warn("read-perm mode override unavailable for factory {}, using global", factoryId, failure);
            return Optional.empty();
        }
    }

    static Optional<Mode> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Mode.valueOf(raw.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException unknown) {
            return Optional.empty();
        }
    }
}
