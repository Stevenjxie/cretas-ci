package com.cretas.aims.blueprint.interview;

import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitRequest;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitResult;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.PlannedChange;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.factory.WarehouseDefaultPurpose;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.quality.quarantine.QuarantineSettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * QC-F4-QUARANTINE-WH-1202: 建厂 AI 的「哪个仓是隔离仓」—— 校验 / 预览 / 落库三处同一口径。
 *
 * <p>答案是客户说的<b>存放区编号或名字原文</b> (python 侧原样透传, 不理解句意)。这里只做<b>精确</b>对照:
 * 本次存放区里的编号/名字, 或本厂已有仓库的编号/唯一名字。对不上就在校验阶段报出来, ⛔ 不替工厂挑仓。
 *
 * <p>落库<b>只调</b> {@link QuarantineSettingsService#designateQuarantineWarehouse} —— 与配置页
 * ({@code QualityHoldSettingsController}) 同一个方法 (契约测试钉住)。没回答 / 「按系统默认」= 不写。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FactoryBuildQuarantineStep {

    static final String GROUP = "隔离仓";

    private final QuarantineSettingsService quarantineSettings;
    private final WarehouseResolver warehouseResolver;

    /** 客户的回答原文; 没回答 = null。 */
    static String answer(ApplyAIInitRequest.SuggestedData sd) {
        if (sd == null || sd.getQuarantineWarehouse() == null || sd.getQuarantineWarehouse().isBlank()) {
            return null;
        }
        return sd.getQuarantineWarehouse().trim();
    }

    /** 本次存放区里按编号或名字精确对上的唯一一条。 */
    static Optional<ApplyAIInitRequest.WarehouseItem> matchSuggested(ApplyAIInitRequest.SuggestedData sd, String text) {
        List<ApplyAIInitRequest.WarehouseItem> items = sd.getWarehouses() == null ? List.of() : sd.getWarehouses();
        List<ApplyAIInitRequest.WarehouseItem> byCode = items.stream().filter(Objects::nonNull)
                .filter(w -> w.getCode() != null && text.equals(w.getCode().trim())).toList();
        if (byCode.size() == 1) {
            return Optional.of(byCode.get(0));
        }
        List<ApplyAIInitRequest.WarehouseItem> byName = items.stream().filter(Objects::nonNull)
                .filter(w -> w.getName() != null && text.equals(w.getName().trim())).toList();
        return byName.size() == 1 ? Optional.of(byName.get(0)) : Optional.empty();
    }

    /** 校验: 对得上返回 null; 对不上返回给客户看的问题。 */
    public String problem(String factoryId, ApplyAIInitRequest.SuggestedData sd) {
        String text = answer(sd);
        if (text == null) {
            return null;
        }
        if (matchSuggested(sd, text).isPresent() || quarantineSettings.findByCodeOrName(factoryId, text).isPresent()) {
            return null;
        }
        return "隔离仓「" + text + "」在本次存放区和本厂仓库里都没对上（按编号或名字精确对照），系统不替你挑仓；"
                + "请说一个存放区的名字或编号，或建完厂到「业务阈值 → 质量扣留设置」里指定";
    }

    /** 预览一行; 没回答 = 不出现。 */
    public Optional<PlannedChange> preview(String factoryId, ApplyAIInitRequest.SuggestedData sd) {
        String text = answer(sd);
        if (text == null) {
            return Optional.empty();
        }
        Optional<String> current = warehouseResolver.resolveQuarantineWarehouseId(factoryId);
        Optional<FactoryWarehouse> existing = quarantineSettings.findByCodeOrName(factoryId, text);
        String label = existing.map(w -> w.getName() + "(" + w.getCode() + ")")
                .or(() -> matchSuggested(sd, text).map(w -> w.getName() + "(" + w.getCode() + ")"))
                .orElse(text);
        PlannedChange c = new PlannedChange();
        c.setGroup(GROUP);
        c.setKey(text);
        c.setDetail("指定 " + label + " 为隔离仓");
        c.setExists(current.isPresent());
        boolean same = current.isPresent() && existing.isPresent() && current.get().equals(existing.get().getId());
        c.setAction(same ? "跳过" : (current.isPresent() ? "覆盖" : "新建"));
        return Optional.of(c);
    }

    /** 落库: 必须在存放区落库之后调用 (指定的可能是本次新建的仓)。 */
    public void apply(String factoryId, ApplyAIInitRequest.SuggestedData sd, ApplyAIInitResult result) {
        String text = answer(sd);
        if (text == null) {
            return;
        }
        Optional<FactoryWarehouse> target = quarantineSettings.findByCodeOrName(factoryId, text)
                .or(() -> matchSuggested(sd, text).flatMap(w -> quarantineSettings.findByCodeOrName(factoryId, w.getCode())));
        if (target.isEmpty()) {
            result.getSkippedWarehouseDefaults().add(WarehouseDefaultPurpose.QUARANTINE_DEFAULT + "(没对上: " + text + ")");
            return;
        }
        quarantineSettings.designateQuarantineWarehouse(factoryId, target.get().getId());
        result.getWrittenWarehouseDefaults().add(WarehouseDefaultPurpose.QUARANTINE_DEFAULT + "→" + target.get().getCode());
        log.info("建厂隔离仓 factoryId={} warehouse={}", factoryId, target.get().getCode());
    }
}
