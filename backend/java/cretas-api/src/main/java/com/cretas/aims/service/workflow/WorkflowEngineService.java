package com.cretas.aims.service.workflow;

import com.cretas.aims.entity.workflow.ApprovalHistory;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Workflow engine — Phase 1 B.3 持久化层入口.
 *
 * <p>替换 Sprint 3 Track-I {@link ApprovalWorkflowExecutor} 的内存实现:
 * <ul>
 *   <li>实例持久化 — Redis hot cache + PG shadow store</li>
 *   <li>状态机推进 — start → condition → ... → approval → end</li>
 *   <li>SpEL 条件评估 — 走 {@link SandboxedSpelEvaluator} 沙箱</li>
 *   <li>启动恢复 — 重启时拉 RUNNING 行重建 Redis</li>
 * </ul>
 *
 * <p><b>当前实现状态 (B.3 skeleton)</b>:
 * <ul>
 *   <li>{@code startWorkflow / evaluateCondition / rebuildRedisFromPg / getCurrentInstance / getHistory} 已实现</li>
 *   <li>{@code transitionNode / cancel} → B.4 完成 DAG advance 逻辑</li>
 * </ul>
 *
 * @since 2026-05-18 (Phase 1 B.3)
 */
public interface WorkflowEngineService {

    /**
     * 检查是否有 active workflow 配置 — caller 用此避免触发 startWorkflow 的 throw 路径,
     * 防止 Spring "rollback-only" 事务陷阱 (Phase 1 prod hotfix 2026-05-18).
     *
     * <p>兼容旧调用方的只读预检。新业务提交应优先调用
     * {@link #startWorkflowIfConfigured}，在同一事务内完成解析和实例创建；
     * 无 workflow 时按明确的“无需审批”业务语义处理，不再回退旧配置。
     *
     * @return true 若 (factoryId, moduleCode) 有 published+enabled workflow.
     *         moduleCode 未映射 → false (不抛, 保持调用侧简洁).
     */
    boolean hasActiveWorkflow(String factoryId, String moduleCode);

    /**
     * Starts the published and enabled Canvas workflow when one is configured.
     *
     * <p>An empty result explicitly means that this business does not require
     * approval. Lookup and instance creation happen in one transaction so callers
     * do not need a racy {@code hasActiveWorkflow} pre-check.
     */
    Optional<ApprovalWorkflowInstance> startWorkflowIfConfigured(
            String factoryId,
            String moduleCode,
            String businessEntityId,
            Map<String, Object> contextJson,
            Long initiatorUserId);

    /**
     * 启动 workflow 实例.
     *
     * <p>流程:
     * <ol>
     *   <li>moduleCode → DecisionType 映射</li>
     *   <li>{@code ApprovalWorkflowService.getActiveByDecisionType} 取 active workflow</li>
     *   <li>创建 instance, 写入 PG + Redis (key {@code aw:instance:{id}})</li>
     *   <li>从 startNode 走到第一个非自动节点 (approval 或 end)</li>
     *   <li>写 {@code START} history record</li>
     * </ol>
     *
     * @param factoryId 工厂 id
     * @param moduleCode 业务模块 (PURCHASE_ORDER / SALES_ORDER / ...)
     * @param businessEntityId 业务实体 id (PO id / SO id)
     * @param contextJson 业务上下文 — SpEL 评估时绑定为 {@code #context.xxx}
     * @param initiatorUserId 发起人, 系统触发时可 NULL
     * @return 创建的实例 (status=RUNNING, 已 walk 到第一个 human/end 节点)
     * @throws IllegalArgumentException moduleCode 未映射, 或无 active workflow
     */
    ApprovalWorkflowInstance startWorkflow(String factoryId,
                                           String moduleCode,
                                           String businessEntityId,
                                           Map<String, Object> contextJson,
                                           Long initiatorUserId);

    /** Start from one exact caller-validated definition, rechecked by the engine. */
    ApprovalWorkflowInstance startWorkflowWithDefinition(
            String factoryId,
            String moduleCode,
            String businessEntityId,
            Map<String, Object> contextJson,
            Long initiatorUserId,
            ApprovalWorkflow expectedWorkflow);

    /**
     * 推进一个节点 (用户审批 / 自动转换 / 超时).
     *
     * <p><b>B.4 实现</b> — DAG advance 逻辑: 找当前 active 节点 outgoing edges,
     * 评估 condition 走第一个 true 的, 重复直到 approval/end. parallel/join
     * 处理多分支.
     *
     * @param instanceId workflow 实例 id
     * @param actorId 操作人 (AUTO_TRANSITION / TIMEOUT 时 NULL)
     * @param actorRole 操作人 role (同上)。B273c: 有工厂操作人时只作参考 —— 实现在写审批记录之前立即
     *                  按 (actorId, 实例工厂) 重读账号 (多数入口此时已持有业务单行锁, 采购 approveOrder /
     *                  付款 financeApprove 等入口没有), 停用 / 不在本厂 403 {@code OA_TASK_FORBIDDEN},
     *                  角色以重读结果为准。
     * @param action APPROVE / REJECT / SKIP / DELEGATE / TIMEOUT / AUTO_TRANSITION
     * @param notes 自由文本备注
     * @return 推进后的实例 (可能仍 RUNNING, 或已到终态)
     */
    ApprovalWorkflowInstance transitionNode(String instanceId,
                                            Long actorId,
                                            String actorRole,
                                            HistoryAction action,
                                            String notes);

    /**
     * 推进指定节点 —— 并行网关下有多个 active 节点时, 调用方必须说清推进的是哪一个。
     *
     * <p>{@code fromNodeId} 非空: 必须是当前 active 节点之一, 否则 409 {@code OA_TASK_NODE_CHANGED}。
     * 为空: 与 5 参版本一致, 按操作人角色在 active 节点里找自己负责的那个
     * (只有一个 active 节点时就是它; 没有匹配 / 无角色时退回第一个)。
     */
    ApprovalWorkflowInstance transitionNode(String instanceId,
                                            Long actorId,
                                            String actorRole,
                                            HistoryAction action,
                                            String notes,
                                            String fromNodeId);

    /** 采购、销售指定节点审批。推进时按调用方工厂重新读取实例。 */
    ApprovalWorkflowInstance transitionNodeForFactory(String factoryId, String instanceId, Long actorId,
                                                      String actorRole, HistoryAction action, String notes,
                                                      String fromNodeId);

    /**
     * SEC-XT-FOLLOW F6: 锁住业务单后才发现实例已结束 —— 本次操作没有执行, 调用方必须报失败,
     * 不能按实例的终态报「已批准 / 已驳回」(被吞掉的驳回不能报成已批准)。
     */
    static com.cretas.aims.exception.BusinessException actionOnEndedInstance(
            ApprovalWorkflowInstance.InstanceStatus status) {
        // SEC-APPROVAL-NODE-1201 R4: 状态显示成本地化文字 (「已通过」), 不露英文枚举名; 文案按请求语言取
        String statusLabel = statusLabel(status);
        return new com.cretas.aims.exception.BusinessException(409,
                com.cretas.aims.i18n.ErrorMessages.text("oaWorkflow.endedAction", "status", statusLabel))
                .withCode("OA_TASK_ALREADY_ENDED")
                .withHint(com.cretas.aims.i18n.ErrorMessages.text("oaWorkflow.endedActionHint"));
    }

    static String statusLabel(ApprovalWorkflowInstance.InstanceStatus status) {
        return status == null ? "—"
                : com.cretas.aims.i18n.ErrorMessages.text("oaWorkflow.status." + status.name());
    }

    /** 调用方看到的节点已不是当前节点, 或没说清看到的是哪个节点 (不按当前节点猜)。 */
    static com.cretas.aims.exception.BusinessException taskNodeChanged() {
        return new com.cretas.aims.exception.BusinessException(409, "审批节点已变化，请刷新待办后重试")
                .withCode("OA_TASK_NODE_CHANGED")
                .withHint("请刷新审批待办并打开当前审批节点，确认节点仍有效后再提交。");
    }

    /**
     * 实例当前 active 节点里「该角色负责的那个」(并行网关有多个时); 单节点 / 没有匹配返回第一个节点, 无节点返回 null。
     * 待办列表用它给出正确的 expectedNodeId。
     */
    String resolveActiveNodeForRole(ApprovalWorkflowInstance instance, String role);

    /**
     * 业务实体查实例 — PurchaseService.findInstanceByPO 用 (B.6).
     *
     * <p>同一 (factoryId, moduleCode, businessEntityId) 理论上至多 1 active.
     */
    Optional<ApprovalWorkflowInstance> getCurrentInstance(String factoryId,
                                                          String moduleCode,
                                                          String businessEntityId);

    /** Latest instance for read models and idempotency checks, including terminal state. */
    Optional<ApprovalWorkflowInstance> getLatestInstance(String factoryId,
                                                         String moduleCode,
                                                         String businessEntityId);

    /** Factory-scoped instance lookup for the unified OA action endpoint. */
    Optional<ApprovalWorkflowInstance> getInstance(String factoryId, String instanceId);

    /** Whether the user may operate the active node, including factory scope. */
    boolean canTransition(ApprovalWorkflowInstance instance, User user);

    /**
     * APPROVAL-INTENT-PERM-1203: 操作人是不是<b>指定的那一个当前节点</b>的处理人 (节点精确, 与
     * {@link #transitionNode} 写入时的放行判据同一份: approverRoles 含角色, 或 approverUserIds 含 id, 或超管)。
     *
     * <p>与 {@link #canTransition} 的区别: canTransition 只要「任一」当前节点放行就 true, 且不认 approverUserIds;
     * 本方法只看 {@code nodeId} 这一个节点。AI 审批工具在预览和执行前都用它, 保证非处理人连预览都看不到。
     *
     * <p>Fail-closed: 实例非 RUNNING、nodeId 不在 currentNodeIds、节点不存在、没有操作人、配置读不出 → false。
     * 调用方负责先把操作人按 (id, factoryId) 重读成「此刻在职」的角色再传进来。
     */
    boolean canActAtNode(ApprovalWorkflowInstance instance, String nodeId, Long actorId, String actorRole);

    /**
     * APPROVAL-INTENT-PERM-1203 (P2-2): 操作人是不是这条审批流<b>任一</b> approval 节点的处理人 (判据同
     * {@link #canActAtNode}: approverRoles 含角色 / approverUserIds 含 id / 超管), 不看实例状态和当前节点。
     *
     * <p>只用于已结束的实例: 那时没有「当前节点」, AI 审批工具靠它决定回「已结束」(参与方) 还是只回 403
     * (旁人不该知道这张单的状态)。Fail-closed: 没有操作人、流程或节点读不出 → false。
     */
    boolean isWorkflowParticipant(ApprovalWorkflowInstance instance, Long actorId, String actorRole);

    /**
     * 时间线 UI — 实例完整历史按时间升序.
     */
    List<ApprovalHistory> getHistory(String factoryId, String instanceId);

    /**
     * SpEL 条件评估 (沙箱化, 经 {@link SandboxedSpelEvaluator}).
     *
     * <p>表达式形如 {@code #context.amount > 30000}, {@code #context.department == 'finance'}.
     *
     * @param spelExpression SpEL 字符串
     * @param context 业务上下文 map, 绑定为 {@code #context}
     * @return true 当且仅当结果是 {@code Boolean.TRUE}
     */
    boolean evaluateCondition(String spelExpression, Map<String, Object> context);

    /**
     * 取消 workflow 实例 — 业务方主动 cancel.
     *
     * <p><b>B.4 实现</b> — 设 status=CANCELLED, completedAt=now, 写 CANCEL history.
     */
    ApprovalWorkflowInstance cancel(String instanceId, Long cancellerUserId, String reason);

    /**
     * 缺陷 27 恢复入口 — 把「绑定定义已变更」而卡死的在途实例作废并按当前定义重开.
     *
     * <h2>为什么需要它</h2>
     *
     * <p>{@code transitionNode} 会用 {@code verifyBoundDefinition} 比对实例创建时绑定的
     * 定义摘要与当前定义摘要, 不等即 409 {@code WORKFLOW_BOUND_DEFINITION_CHANGED}.
     * 通过与驳回<b>两条路都走这道闸</b> ⇒ 改过一次已发布定义之后, 该链上所有在途单据
     * 通过不了也驳回不了, 而产品内此前<b>没有任何恢复入口</b>
     * (LIUSHANMEN 生产实证: PO-20260901-0001 / 实例 851d0845-…).
     *
     * <p>⚠️ 摘要喂的是 {@code nodesJson} 整串, 其中含 {@code position:{x,y}} ⇒
     * <b>在画布上挪动一个节点一像素并保存, 就会砸掉这条链上全部在途审批</b>。
     * 触发面是日常操作, 不是罕见事故 —— 所以这个入口按「会经常用」设计, 不是藏起来的后门。
     *
     * <h2>语义: 作废并自动重开 (owner 2026-09-01 拍板)</h2>
     *
     * <ol>
     *   <li>旧实例 → CANCELLED, 写 CANCEL history (reason 落库)</li>
     *   <li>按<b>当前</b>启用定义新建实例, 沿用原 businessEntityId / context / 发起人</li>
     *   <li>审批<b>从头重走一遍</b> ⇒ 结构上不可能"跳过已走过的审批"</li>
     * </ol>
     *
     * <p>⛔ 刻意<b>不</b>提供「静默重绑摘要后原地继续」——那等于把「审批依据中途换过」
     * 藏起来。本方法把换绑这件事变成一次显式的作废+重开, 并在新实例 contextJson 的
     * {@code approvalRebind} 块里留痕 (原实例 id / 前后摘要 / 操作人 / 原因 / 被作废时
     * 停在哪个节点 / 丢弃了几条已通过的审批)。
     *
     * <p>业务方状态不需要跟着改: 旧实例 CANCELLED 与新实例 RUNNING 在同一事务内完成,
     * 单据始终有且只有一个 RUNNING 实例 ⇒ {@code getCurrentInstance} 全程可解,
     * PurchaseOrder 之类的 {@code WORKFLOW_RUNNING} 投影保持正确。
     *
     * @param factoryId  租户 id — 必须与实例所属租户一致, 否则 404
     * @param instanceId 卡住的在途实例 id
     * @param operatorUserId 执行恢复的管理员 (留痕用, 不可为 null)
     * @param reason     恢复原因 (留痕用, 不可为空)
     * @return 按当前定义新建的 RUNNING 实例
     * @throws com.cretas.aims.exception.BusinessException 409 当实例不是 RUNNING,
     *         或当绑定摘要与当前定义<b>一致</b>(没卡住就不给重开, 防止拿它跳过审批)
     * @since 2026-09-01 (缺陷 27)
     */
    ApprovalWorkflowInstance restartWithCurrentDefinition(String factoryId,
                                                          String instanceId,
                                                          Long operatorUserId,
                                                          String reason);

    /**
     * issue #20 — 查 user 角色待审的 RUNNING instances.
     *
     * <p>过滤逻辑:
     * <ol>
     *   <li>SQL filter: factoryId + status=RUNNING + (moduleCode=? 若非空)</li>
     *   <li>对每个 instance: 取 workflow.nodesJson, 找 currentNodeIds 中
     *       type=approval 节点, 检查 config.approverRoles 是否含 userRole</li>
     *   <li>{@code factory_super_admin} 总是匹配全部 (兜底)</li>
     *   <li>按 initiatedAt DESC 排序 (来自 SQL)</li>
     *   <li>内存分页 (pageable.offset / pageSize)</li>
     * </ol>
     *
     * <p>性能: in-memory filter 因 workflow.nodesJson 在 JSONB 不便 SQL filter.
     * Phase 1 数据量预期低 (< 100 实例/工厂/天), 可接受. 后续 Phase 量大时
     * 可缓存 workflow nodes 或拍平 approver_roles 单表.
     *
     * @param factoryId 工厂 id
     * @param userRole user.roleCode (e.g. "finance_manager")
     * @param moduleCode 可空 — 过滤业务模块
     * @param pageable 分页参数 (page from 0)
     * @return Page of instances sorted by initiatedAt DESC
     * @since 2026-05-18 (issue #20)
     */
    Page<ApprovalWorkflowInstance> findPendingForRole(
            String factoryId, String userRole, String moduleCode, Pageable pageable);

    /**
     * 启动 hook — 从 PG 重建 Redis state.
     *
     * <p>实现注解 {@code @EventListener(ApplicationReadyEvent.class)}, 应用启动后
     * 扫所有 factory 的 RUNNING 实例 HSET 进 Redis (key {@code aw:instance:{id}}).
     * Redis fail-open: 重建失败仅 log warning, PG 仍是 source of truth.
     */
    void rebuildRedisFromPg();

    /**
     * Sprint 5 Track A — "我创建的工作流" personal view.
     *
     * <p>查 user 作为 initiator 的 workflow instances. 跨 status 跨 module 返全部.
     * UI 调用方应根据 status 用不同 tag 显示 (RUNNING 黄 / APPROVED 绿 / REJECTED 红 / CANCELLED 灰).
     *
     * @param factoryId 工厂 id
     * @param userId 当前登录 user.id
     * @param pageable 分页参数 (page from 0)
     * @return Page of instances sorted by initiatedAt DESC
     * @since 2026-05-19
     */
    Page<ApprovalWorkflowInstance> findCreatedBy(
            String factoryId, Long userId, Pageable pageable);

    /**
     * Sprint 5 Track A — "我参与的工作流" personal view.
     *
     * <p>查 user 作为 actor 操作过的 workflow instances (通过 ApprovalHistory).
     * Distinct 因同一 user 可能多次操作同一实例.
     *
     * @param factoryId 工厂 id
     * @param userId 当前登录 user.id
     * @param pageable 分页参数 (page from 0)
     * @return Page of instances sorted by initiatedAt DESC
     * @since 2026-05-19
     */
    Page<ApprovalWorkflowInstance> findParticipatedBy(
            String factoryId, Long userId, Pageable pageable);

    /** Personal OA "已处理": instances on which this user performed an action. */
    Page<ApprovalWorkflowInstance> findActedBy(
            String factoryId, Long userId, Pageable pageable);

    /**
     * Personal OA "抄送我的": persisted notify-node transitions addressed to the
     * current user explicitly or through the user's role.
     */
    Page<ApprovalWorkflowInstance> findCopiedTo(
            String factoryId, Long userId, String userRole, Pageable pageable);

    /**
     * Sprint 6 W1-B — "工作流处理" admin view (super-admin only).
     *
     * <p>列出当前 factory 下所有 RUNNING workflow 实例 (跨 module 跨 initiator
     * 跨 role). 给 super-admin / platform_admin 看全局视角, 用于:
     * <ul>
     *   <li>排查卡住的流程 (谁在审, 多久没动)</li>
     *   <li>跨部门协调 (找负责人)</li>
     *   <li>Bulk admin 操作 — Sprint 6 W4+ 加 force-cancel / delegate</li>
     * </ul>
     *
     * <p>注意: 此方法 <b>不做 role-based 过滤</b> — 调用方 controller 必须用
     * {@code @RequireRole({"factory_super_admin", "platform_admin"})}
     * 守门, 否则普通 user 可看全部 instances 违反 RBAC.
     *
     * @param factoryId 工厂 id
     * @param pageable 分页参数 (page from 0)
     * @return Page of RUNNING instances sorted by initiatedAt DESC
     * @since 2026-05-19 (Sprint 6 W1-B)
     */
    Page<ApprovalWorkflowInstance> listAllRunning(
            String factoryId, Pageable pageable);
}
