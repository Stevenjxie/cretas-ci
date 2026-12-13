package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * B285-N1 「超出来源订单的在产抵其他订单」工厂开关的 AI 写入口 (问题 B: 以后是否自动开启)。
 *
 * <p>与导入对账容差同一套: 预览只读当前值不写; 只有对话确认流程认领了预览凭证 (带回预览时的当前值快照)
 * 才写, 写后记 operation_logs。AI 入口只允许本厂配置角色，配置页沿用页面自身权限。</p>
 */
@Service
@RequiredArgsConstructor
public class WipOverflowConfig {
    public static final String ACTION = "UPDATE_WIP_OVERFLOW_POLICY";
    public static final String SETTING = "wipOverflowOffsetsOtherOrders";
    private final FactorySettingsRepository settings;
    private final OperationLogRepository logs;
    private final AuthenticatedToolPrincipalFactory principals;
    private final ToolPrincipalPolicy principalPolicy;
    private final ObjectMapper json;

    /** 问题 B 是否给这个人看: 与配置页同一份可改角色, 只认本厂工厂用户。 */
    public static boolean canEdit(AuthenticatedActor actor, String factoryId) {
        return actor != null && actor.type() == AuthenticatedActorType.FACTORY_USER
                && factoryId != null && factoryId.equals(actor.factoryId())
                && actor.role() != null && FactoryConfigAuthorization.ROLES.contains(actor.role());
    }

    /** 当前开关 (无设置行 = 关)。只读, 不需要配置权限。 */
    public boolean isEnabled(String factoryId) {
        return Boolean.TRUE.equals(settings.findWipOverflowOffsetsOtherOrdersByFactoryId(factoryId));
    }

    public Snapshot preview(String factoryId) {
        authorize(factoryId);
        return snapshot(settings.findByFactoryId(factoryId).orElse(null));
    }

    /**
     * @param expected 确认流程认领凭证后带回的预览快照; 没有就是没经过确认, 一律不写
     */
    @Transactional
    public boolean update(String factoryId, boolean enabled, Snapshot expected) {
        long userId = authorize(factoryId);
        if (expected == null) {
            throw new BusinessException(403, "请先预览并确认本厂的在产挪用设置变更");
        }
        var row = settings.findByFactoryId(factoryId).orElse(null);
        Snapshot current = snapshot(row);
        if (!expected.equals(current)) throw stale();
        if (current.enabled() == enabled) return enabled;

        if (row == null) row = FactorySettings.builder().factoryId(factoryId).createdBy(userId).build();
        row.setWipOverflowOffsetsOtherOrders(enabled);
        row.setUpdatedBy(userId);
        row.setLastModifiedAt(LocalDateTime.now());
        try {
            settings.saveAndFlush(row);
        } catch (ObjectOptimisticLockingFailureException | DataIntegrityViolationException conflict) {
            throw stale();
        }
        audit(factoryId, userId, null, current.enabled(), enabled);
        return enabled;
    }

    /** 配置页已校验提交版本。整行保存和开关留痕必须一起提交或回滚。 */
    @Transactional
    public FactorySettings savePageChange(FactorySettings row, boolean before) {
        // JwtAuthInterceptor and @RequireRole already admitted this request. AI authorization
        // additionally reloads roles and checks production capability, which Canvas never required.
        var actor = AuthenticatedActor.fromCurrentRequest()
                .filter(a -> a.hasFactoryBypass() || (a.type() == AuthenticatedActorType.FACTORY_USER
                        && row.getFactoryId().equals(a.factoryId())))
                .orElseThrow(() -> new BusinessException(403, "无权修改本厂设置"));
        String identity = null;
        if (actor.isPlatformAdmin()) {
            var request = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
            String username = (String) request.getAttribute("username");
            identity = actor.platformAuditIdentity(username == null ? actor.role() : username);
        } else {
            row.setUpdatedBy(actor.id());
            if (row.getId() == null) row.setCreatedBy(actor.id());
        }
        FactorySettings saved = settings.saveAndFlush(row);
        try {
            audit(saved.getFactoryId(), actor.id(), identity, before, Boolean.TRUE.equals(saved.getWipOverflowOffsetsOtherOrders()));
        } catch (DataIntegrityViolationException failure) {
            throw new BusinessException(409, "无法写入操作日志，工厂设置未保存", failure);
        }
        return saved;
    }

    private void audit(String factoryId, long userId, String identity, boolean before, boolean enabled) {
        logs.saveAndFlush(OperationLog.builder()
                .factoryId(factoryId).userId(userId).username(identity).module("FACTORY_CONFIG").action(ACTION)
                .entityType("WIP_OVERFLOW_POLICY").entityId(factoryId)
                .oldValue(Map.of(SETTING, before)).newValue(Map.of(SETTING, enabled))
                .diff(List.of(Map.of("field", SETTING, "from", before, "to", enabled)))
                .summary(enabled ? "开启：超出来源订单的在产抵其他订单" : "关闭：超出来源订单的在产只抵本单")
                .build());
    }

    public Snapshot confirmedSnapshot(String stored) {
        try {
            var values = json.readTree(stored);
            if (!values.required("enabled").isBoolean()) throw stale();
            return new Snapshot(values.required("settingsId").intValue(), values.required("version").longValue(),
                    values.required("enabled").booleanValue());
        } catch (BusinessException stale) {
            throw stale;
        } catch (Exception invalid) {
            throw stale();
        }
    }

    private long authorize(String factoryId) {
        return Long.parseLong(FactoryConfigAuthorization.require(factoryId, principals, principalPolicy,
                AuthenticatedActor.fromCurrentExecution().orElse(null)).principalId());
    }

    private static Snapshot snapshot(FactorySettings row) {
        return row == null ? new Snapshot(0, -1, false)
                : new Snapshot(row.getId(), row.getVersion(), Boolean.TRUE.equals(row.getWipOverflowOffsetsOtherOrders()));
    }

    private static BusinessException stale() {
        return new BusinessException(409, "工厂设置已变化，请重新预览后再确认")
                .withCode("PREVIEW_STALE").withHint("请核对本厂当前的在产挪用设置并重新预览");
    }

    public record Snapshot(int settingsId, long version, boolean enabled) {}
}
