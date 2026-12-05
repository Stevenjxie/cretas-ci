package com.cretas.aims.security;

import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.utils.SecurityUtils;

import java.util.Map;
import java.util.Optional;

/**
 * 审批人 / 执行人一律以服务端认证主体为准。
 *
 * <p>请求体或 AI 工具参数里仍可能带着 {@code approverId} / {@code executorId} (老客户端在传, 传的就是当前登录人):
 * <ul>
 *   <li>没带: 取认证主体, 照常;</li>
 *   <li>带了且就是本人: 照常;</li>
 *   <li>带了且是别人: 400 拒绝, 调用方必须在任何写入之前调用本方法。</li>
 * </ul>
 * 状态码与文案沿用 {@code QualityDispositionController} 的先例 (「审批人必须与当前登录用户一致」)。
 * 这里只做身份绑定, 不判「能不能批 / 能不能自批」—— 那是权限码、审批流节点与 FactorySelfApprovalGate 的事。
 */
public final class ActorIdentityGuard {

    public static final String ACTOR_IDENTITY_MISMATCH = "ACTOR_IDENTITY_MISMATCH";
    public static final String ACTOR_IDENTITY_UNKNOWN = "ACTOR_IDENTITY_UNKNOWN";

    private ActorIdentityGuard() {
    }

    /** Resolve only the authenticated factory user's own row for permission decisions. */
    public static Optional<com.cretas.aims.entity.User> resolveFactoryUser(
            com.cretas.aims.repository.UserRepository users, Long id) {
        return resolveFactoryUser(users, id, AuthenticatedActor.fromCurrentExecution().orElse(null));
    }

    /** Resolve permission-bearing users only from the authenticated factory identity. */
    public static Optional<com.cretas.aims.entity.User> resolveFactoryUser(
            com.cretas.aims.repository.UserRepository users, Long id, AuthenticatedActor actor) {
        if (actor == null || actor.type() != AuthenticatedActorType.FACTORY_USER
                || id == null || !id.equals(actor.id()) || actor.factoryId() == null
                || actor.factoryId().isBlank()) {
            return Optional.empty();
        }
        return users.findByIdAndFactoryId(id, actor.factoryId());
    }

    /**
     * B260: 落「谁做的」时按已认证主体的类型解析操作人。平台账号与工厂账号是两张表, 数值编号可以相同;
     * 平台主体按编号查工厂 users 会记成另一个人。平台主体 (且编号就是本人) 返回不落库的平台身份,
     * 不查 users; 其余只取本厂账号, 别厂同号账号查不到。
     */
    public static java.util.Optional<com.cretas.aims.entity.User> resolveActingUser(
            com.cretas.aims.repository.UserRepository users, Long actorId, String factoryId) {
        java.util.Optional<AuthenticatedActor> actor = AuthenticatedActor.fromCurrentExecution();
        if (actor.isPresent() && actor.get().isPlatformAdmin() && actorId != null
                && actorId.equals(actor.get().id())) {
            com.cretas.aims.entity.User platform = new com.cretas.aims.entity.User();
            platform.setId(actorId);
            platform.setFullName("平台管理员#" + actorId);
            platform.setRoleCode(actor.get().role() != null ? actor.get().role() : "platform_admin");
            return java.util.Optional.of(platform);
        }
        return users.findByIdAndFactoryId(actorId, factoryId);
    }

    /**
     * SEC-APPROVAL-NODE-1201 R6: 落「谁做的」编号时同时落类型, 判定与 {@link #resolveActingUser} 完全一致:
     * 当前执行主体是平台账号且编号就是本人 → 平台; 其余 → 工厂账号。
     */
    public static AuthenticatedActorType actingActorType(Long actorId) {
        return AuthenticatedActor.fromCurrentExecution()
                .filter(actor -> actor.isPlatformAdmin() && actorId != null && actorId.equals(actor.id()))
                .map(actor -> AuthenticatedActorType.PLATFORM_ADMIN)
                .orElse(AuthenticatedActorType.FACTORY_USER);
    }

    /** 两个 (类型, 编号) 是不是同一个人。存量行类型为空按工厂账号算 (V20261201_31 的默认值)。 */
    public static boolean sameActor(AuthenticatedActorType typeA, Long idA, AuthenticatedActorType typeB, Long idB) {
        return idA != null && idA.equals(idB) && orFactory(typeA) == orFactory(typeB);
    }

    private static AuthenticatedActorType orFactory(AuthenticatedActorType type) {
        return type != null ? type : AuthenticatedActorType.FACTORY_USER;
    }

    /** HTTP 入口: 认证主体取 {@code JwtAuthInterceptor} 写入的 userId。 */
    public static Long requireCurrentUser(Long claimedId, String actorLabel) {
        return requireSelf(claimedId, SecurityUtils.currentUserId(), actorLabel);
    }

    public static Long requireFactoryToolActor(String factoryId, Map<String, Object> context) {
        return AuthenticatedActor.fromCurrentExecution()
                .or(() -> explicitToolActor(context))
                .filter(actor -> actor.type() == AuthenticatedActorType.FACTORY_USER)
                .filter(actor -> factoryId != null && factoryId.equals(actor.factoryId()))
                .map(AuthenticatedActor::id)
                .orElseThrow(() -> new BusinessException(403, ErrorMessages.text("tool.factoryActorRequired"))
                        .withCode(ACTOR_IDENTITY_UNKNOWN));
    }

    private static Optional<AuthenticatedActor> explicitToolActor(Map<String, Object> context) {
        return context != null && context.get(ToolRbacGuard.SUBJECT_KEY) instanceof AuthenticatedActor actor
                ? Optional.of(actor) : Optional.empty();
    }

    /**
     * @param claimedId       调用方声称的人 (请求体 / 工具参数), 可空
     * @param authenticatedId 服务端认证主体 (令牌 / AI 执行上下文)
     * @param actorLabel      给用户看的称呼, 如「审批人」「处置执行人」
     * @return 认证主体 id, 调用方只能用这个值落库
     */
    public static Long requireSelf(Long claimedId, Long authenticatedId, String actorLabel) {
        if (authenticatedId == null) {
            throw new BusinessException(403, "无法确认" + actorLabel + "身份")
                    .withCode(ACTOR_IDENTITY_UNKNOWN)
                    .withHint("请重新登录后再操作");
        }
        if (claimedId != null && !claimedId.equals(authenticatedId)) {
            throw new BusinessException(400, actorLabel + "必须与当前登录用户一致")
                    .withCode(ACTOR_IDENTITY_MISMATCH)
                    .withHint("请用" + actorLabel + "本人的账号登录后再操作");
        }
        return authenticatedId;
    }
}
