package com.cretas.aims.blueprint.interview;

import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Assembly adapter over the existing threshold schema; never changes global defaults.
 *
 * <p>QC-HOLD-SCOPE-CONFIG-1201: 写入委托 {@link FactoryThresholdValueWriter} —— 与配置页开关卡片是
 * <b>同一个 service 方法</b>, 校验与落库只有一份。
 */
@Service
@ConditionalOnProperty(name = "cretas.platform.factory-assembly.enabled", havingValue = "true")
public class AssemblyThresholdWriter {
    private final FactoryThresholdValueWriter writer;

    @Autowired
    public AssemblyThresholdWriter(FactoryThresholdValueWriter writer) {
        this.writer = writer;
    }

    /** 单测装配用: 与容器里同一套逻辑。 */
    public AssemblyThresholdWriter(FactoryThresholdRepository rows, ThresholdResolverService resolver) {
        this(new FactoryThresholdValueWriter(rows, resolver));
    }

    public void validate(String factoryId, String key, String value) {
        writer.validate(factoryId, key, value);
    }

    public void upsert(String factoryId, String key, String value) {
        writer.upsert(factoryId, key, value);
    }
}
