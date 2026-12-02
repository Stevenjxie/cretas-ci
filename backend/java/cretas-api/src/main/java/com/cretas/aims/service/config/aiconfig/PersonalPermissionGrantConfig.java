package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.canvas.ThresholdKeyCatalog;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 可配置权限的按人授权名单 —— 唯一写入口 (SEC-PERSON-GRANT-1202, Steve 12-01)。
 *
 * <p>名单存工厂阈值: key = 岗位名单 key + {@code _users}, 值 = 逗号分隔的 user id。阈值配置页
 * ({@code CanvasThresholdsController}) 与 AI 配置 ({@code factory_config_agent} 的
 * {@code update_personal_permission_grant}, 先预览、确认后写) 都只经 {@link #write} 落库:
 * <ul>
 *   <li>每个 id 必须是本厂账号 (users.factory_id = 本厂); 任一不属于 ⇒ 整个写入拒绝, 400, 提示里写出是哪个 id。</li>
 *   <li>只能写在具体工厂, 不许写全局 '*' 行 (名单不许跨厂继承)。</li>
 *   <li>每次改名单记一行操作日志 (module=PERMISSION_CONFIG): 谁、何时、给谁开 / 关了哪个码。</li>
 * </ul>
 * 读侧 (只认本厂行、只认本厂账号) 见 {@code PermissionServiceImpl#personallyGranted}。
 */
@Service
@RequiredArgsConstructor
public class PersonalPermissionGrantConfig {
    public static final String ACTION = "UPDATE_PERSONAL_PERMISSION_GRANT";
    public static final String MODULE = "PERMISSION_CONFIG";
    public static final String ENTITY_TYPE = "PERSONAL_PERMISSION_GRANT";
    /** 阈值值列 VARCHAR(100)。 */
    private static final int VALUE_MAX_LENGTH = 100;

    private final FactoryThresholdRepository rows;
    private final ThresholdResolverService resolver;
    private final UserRepository users;
    private final OperationLogRepository logs;
    private final AuthenticatedToolPrincipalFactory principals;
    private final ToolPrincipalPolicy principalPolicy;
    private final ObjectMapper json;

    /** 写名单的人 (操作日志用)。平台账号经阈值页写时 type 记 PLATFORM_*, 与同号工厂账号区分。 */
    public record Actor(Long userId, String actorType) {
        public static Actor ofCurrentRequest() {
            return AuthenticatedActor.fromCurrentExecution()
                    .map(a -> new Actor(a.id(), a.type() == null ? null : a.type().name()))
                    .orElse(new Actor(null, null));
        }
    }

    /** 某码在本厂的当前名单 (AI 预览 / 确认时核对用)。 */
    public record Snapshot(String permissionCode, List<Long> users) {}

    // ==================== 校验 ====================

    /**
     * 解析并校验名单: 只认数字 id, 去重保序; 每个 id 必须是本厂账号。任一不合格 ⇒ 400 点名该 id, 什么都不写。
     */
    public List<Long> validate(String factoryId, String grantKey, String rawValue) {
        if (!ThresholdKeys.isPersonalGrantKey(grantKey)) {
            throw new BusinessException(400, "不是可按人授权的权限名单: " + grantKey);
        }
        if (factoryId == null || factoryId.isBlank() || FactoryThreshold.GLOBAL_FALLBACK_FACTORY_ID.equals(factoryId)) {
            throw new BusinessException(400, "按人授权名单只能配在具体工厂, 不能写全局默认")
                    .withHintTarget("thresholdValue");
        }
        String value = rawValue == null ? "" : rawValue.trim();
        if (value.length() > VALUE_MAX_LENGTH) {
            throw new BusinessException(400, "名单最长 " + VALUE_MAX_LENGTH + " 字符 (当前 " + value.length() + ")")
                    .withHintTarget("thresholdValue");
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (String token : value.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            final Long id;
            try {
                id = Long.valueOf(t);
            } catch (NumberFormatException notAnId) {
                throw new BusinessException(400, "用户编号不是数字: " + t + " (名单填本厂账号的用户编号, 逗号分隔)")
                        .withHintTarget("thresholdValue");
            }
            ids.add(id);
        }
        for (Long id : ids) {
            boolean ownFactory = users.findByIdAndFactoryId(id, factoryId)
                    .filter(u -> id.equals(u.getId()) && factoryId.equals(u.getFactoryId()))
                    .isPresent();
            if (!ownFactory) {
                throw new BusinessException(400, "用户 " + id + " 不是本厂账号, 整个名单未保存")
                        .withHint("请只填本厂账号的用户编号")
                        .withSeverity("warning")
                        .withHintTarget("thresholdValue");
            }
        }
        return new ArrayList<>(ids);
    }

    // ==================== 唯一写入口 ====================

    /**
     * 写名单 (新建或覆盖本厂行), 失效解析器缓存, 记操作日志。
     *
     * @param expectedCurrent 非 null 时 (AI 确认) 与库里当前名单不一致 ⇒ 409, 不按旧预览写
     */
    @Transactional
    public FactoryThreshold write(String factoryId, String grantKey, String rawValue, Actor actor, String channel,
                                  List<Long> expectedCurrent) {
        List<Long> target = validate(factoryId, grantKey, rawValue);
        FactoryThreshold row = rows.findByFactoryIdAndThresholdKey(factoryId, grantKey).orElse(null);
        List<Long> before = row == null ? List.of() : new ArrayList<>(PermissionServiceImpl.parseUserIds(row.getThresholdValue()));
        if (expectedCurrent != null && !new LinkedHashSet<>(expectedCurrent).equals(new LinkedHashSet<>(before))) {
            throw stale();
        }
        String stored = joinIds(target);
        if (row == null) {
            row = FactoryThreshold.builder()
                    .factoryId(factoryId)
                    .thresholdKey(grantKey)
                    .category(ThresholdKeyCatalog.categoryOf(grantKey))
                    .valueType(ThresholdValueType.STRING)
                    .thresholdValue(stored)
                    .defaultValue("")
                    .description("按人授权名单 (" + PermissionServiceImpl.permissionCodeOfPersonalGrantKey(grantKey)
                            + "): 逗号分隔的本厂用户编号")
                    .enabled(true)
                    .build();
        } else {
            row.setThresholdValue(stored);
            row.setEnabled(true);
        }
        FactoryThreshold saved = rows.saveAndFlush(row);
        resolver.invalidate(factoryId, grantKey);
        audit(factoryId, grantKey, before, target, actor, channel);
        return saved;
    }

    private void audit(String factoryId, String grantKey, List<Long> before, List<Long> after, Actor actor,
                       String channel) {
        List<Long> granted = new ArrayList<>(after);
        granted.removeAll(before);
        List<Long> revoked = new ArrayList<>(before);
        revoked.removeAll(after);
        String code = PermissionServiceImpl.permissionCodeOfPersonalGrantKey(grantKey);
        Map<String, Object> oldValue = new LinkedHashMap<>();
        oldValue.put("users", before);
        Map<String, Object> newValue = new LinkedHashMap<>();
        newValue.put("users", after);
        newValue.put("channel", channel);
        newValue.put("actorType", actor == null ? null : actor.actorType());
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("field", grantKey);
        diff.put("permissionCode", code);
        diff.put("granted", granted);
        diff.put("revoked", revoked);
        logs.saveAndFlush(OperationLog.builder()
                .factoryId(factoryId)
                .userId(actor == null ? null : actor.userId())
                .module(MODULE).action(ACTION)
                .entityType(ENTITY_TYPE).entityId(code)
                .oldValue(oldValue).newValue(newValue)
                .diff(List.of(diff))
                .summary("按人授权 " + code + ": 开 " + granted + " 关 " + revoked + " (" + channel + ")")
                .build());
    }

    // ==================== AI 配置 (先预览, 确认后写) ====================

    /** AI 预览: 本厂获授权管理员才能看/改; 返回当前名单。 */
    public Snapshot preview(String factoryId, String permissionCode) {
        authorize(factoryId);
        String grantKey = grantKeyOf(permissionCode);
        return new Snapshot(permissionCode, currentUsers(factoryId, grantKey));
    }

    /** AI 预览要展示的目标名单 (与确认时同一份计算; 校验失败当场 400)。 */
    public List<Long> plan(String factoryId, String permissionCode, String operation, String userIds) {
        authorize(factoryId);
        String grantKey = grantKeyOf(permissionCode);
        List<Long> current = currentUsers(factoryId, grantKey);
        return validate(factoryId, grantKey, joinIds(apply(current, operation, userIds)));
    }

    /** AI 确认后写: 必须带确认过的预览快照, 当前名单变了就 409。 */
    @Transactional
    public List<Long> updateConfirmed(String factoryId, String permissionCode, String operation, String userIds,
                                      Snapshot confirmed) {
        long actorId = authorize(factoryId);
        if (confirmed == null || !Objects.equals(confirmed.permissionCode(), permissionCode)) {
            throw stale();
        }
        String grantKey = grantKeyOf(permissionCode);
        List<Long> target = apply(confirmed.users(), operation, userIds);
        write(factoryId, grantKey, joinIds(target), new Actor(actorId, "FACTORY_USER"), "AI_CONFIG", confirmed.users());
        return target;
    }

    public Snapshot confirmedSnapshot(String stored) {
        try {
            var values = json.readTree(stored);
            List<Long> ids = new ArrayList<>();
            values.required("users").forEach(node -> ids.add(node.asLong()));
            return new Snapshot(values.required("permissionCode").asText(), ids);
        } catch (Exception invalid) {
            throw stale();
        }
    }

    private List<Long> currentUsers(String factoryId, String grantKey) {
        return rows.findByFactoryIdAndThresholdKey(factoryId, grantKey)
                .map(r -> (List<Long>) new ArrayList<>(PermissionServiceImpl.parseUserIds(r.getThresholdValue())))
                .orElse(List.of());
    }

    private static List<Long> apply(List<Long> current, String operation, String userIds) {
        Set<Long> requested = PermissionServiceImpl.parseUserIds(userIds);
        if (requested.isEmpty() && !"REPLACE".equals(normalize(operation))) {
            throw new BusinessException(400, "请给出要开通或关闭的用户编号");
        }
        Set<Long> result = new LinkedHashSet<>(current);
        switch (normalize(operation)) {
            case "ADD" -> result.addAll(requested);
            case "REMOVE" -> result.removeAll(requested);
            case "REPLACE" -> {
                result.clear();
                result.addAll(requested);
            }
            default -> throw new BusinessException(400, "按人授权操作只能是 ADD / REMOVE / REPLACE");
        }
        return new ArrayList<>(result);
    }

    private static String normalize(String operation) {
        return operation == null ? "" : operation.trim().toUpperCase(Locale.ROOT);
    }

    private static String grantKeyOf(String permissionCode) {
        String grantKey = PermissionServiceImpl.personalGrantKeyOf(permissionCode);
        if (grantKey == null) {
            throw new BusinessException(400, "这个权限不支持按人授权: " + permissionCode);
        }
        return grantKey;
    }

    private long authorize(String factoryId) {
        return Long.parseLong(FactoryConfigAuthorization.require(factoryId, principals, principalPolicy,
                AuthenticatedActor.fromCurrentExecution().orElse(null)).principalId());
    }

    private static String joinIds(List<Long> ids) {
        return String.join(",", ids.stream().map(String::valueOf).toList());
    }

    private static BusinessException stale() {
        return new BusinessException(409, "按人授权名单已变化，请重新预览后再确认")
                .withCode("PREVIEW_STALE").withHint("请重新读取本厂当前名单");
    }
}
