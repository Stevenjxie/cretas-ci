package com.cretas.aims.service.workflow;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserAuthorizationState;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.security.AuthenticatedActorType;

/**
 * B273c: 审批动作写入前立即按 (actorId, factoryId) 重读审批人的在职状态与角色。
 *
 * <p>调用方 (控制器 / AI 工具 / 业务服务入口) 手里的角色与在职状态是更早读的 —— 之后账号被停用或改了角色,
 * 不能再按旧身份批。审批引擎 {@code transitionNode} 与不一定走到引擎的审批入口 (如小结撤销) 共用这一份判定。
 *
 * <ul>
 *   <li>当前执行主体是平台账号且编号就是本人 → 平台账号不在工厂 users 表, 返回调用方角色
 *       (判定同 {@link ActorIdentityGuard#actingActorType});</li>
 *   <li>其余按工厂账号重读: 查不到 (不存在 / 已删除 / 别厂) 或已停用 → 403 {@code OA_TASK_FORBIDDEN};
 *       否则返回账号上的角色 (调用方传的角色不再作数)。</li>
 * </ul>
 *
 * <p>用标量投影 {@link UserRepository#findAuthorizationState}, 不走实体: 同一事务里先前载入的 User 实体在一级缓存里,
 * 按实体再查会拿回旧字段。
 */
public final class ApprovalActorReload {

    public static final String FORBIDDEN_CODE = "OA_TASK_FORBIDDEN";

    private ApprovalActorReload() {
    }

    /** @param actorId 非空的操作人编号 (系统动作不要调用本方法) */
    public static String reloadActiveRole(UserRepository users, String factoryId, Long actorId, String callerRole) {
        if (actorId == null) {
            throw forbidden();
        }
        if (ActorIdentityGuard.actingActorType(actorId) == AuthenticatedActorType.PLATFORM_ADMIN) {
            return callerRole;
        }
        UserAuthorizationState state = users.findAuthorizationState(actorId, factoryId)
                .filter(s -> Boolean.TRUE.equals(s.active()))
                .orElseThrow(ApprovalActorReload::forbidden);
        return state.roleCode();
    }

    private static BusinessException forbidden() {
        return new BusinessException(403, "当前账号已停用或不是本工厂的在职账号，不能审批")
                .withCode(FORBIDDEN_CODE)
                .withHint("请刷新后由当前审批节点的在职处理人审批");
    }
}
