-- APPROVAL-INTENT-PERM-1203: 审批意图不再按系统配置权限拦截, 授权 = 审批引擎「当前节点处理人」判定。
--
-- 现象 (prod F006, 2026-12-03): 财务经理 (uid 1551) 在 web 工作台点「预览」, 前端以 previewOnly 调
-- POST /api/mobile/F006/ai-intents/execute (意图 APPROVAL_ACTION_EXECUTE), 返回 HTTP 200 但 status=NO_PERMISSION,
-- 提示需要系统配置读写权限。原因: 线上全局意图行的 required_permission 被填成了系统配置读写码 (仓库里的种子迁移
-- V20260822_05 / _08 都没有填, WriteIntentRequiredPermissionContractTest.EXEMPT 也写明这条故意不登记, 推断为手工回填)。
-- 系统配置读写是管理员权限, 财务经理等审批节点处理人本来就没有; 不给财务经理加这个码 (会连带放开系统配置)。
--
-- 口径:
--   1. 本意图的授权在工具和引擎里: ApprovalActionExecuteTool#check (本厂在职账号重读 + 当前节点处理人 + 节点精确
--      canActAtNode(expectedNodeId), 预览与执行共用), 引擎写入前 B273c 再按 (id, 厂) 重读一次操作人。
--   2. 所以把该意图行上的 required_permission / required_roles 一起清空 (两者都会在意图层把处理人拦在工具之前;
--      表上有 UNIQUE(intent_code), 每个意图只有一行, 写法不依赖 factory_id)。只改未软删的行; 已经是空的行不动 (幂等, 重跑命中 0 行)。
--   3. 工具层 ToolRbacEnforcer 的同名映射同一 PR 删除 (否则预览走 WriteConversationAdmission 仍会被拦)。
--   4. 意图配置按码直查 (getIntentByCode 不走缓存); 列表类缓存 1h TTL, 不影响执行入口的判定。
--
-- 先把命中的行 (id, 厂, 旧值) 写进备份表, 再按备份表清空。回滚 (只回本迁移改过、此后没人再动过的行):
--   UPDATE ai_intent_configs c
--      SET required_permission = b.old_required_permission, required_roles = b.old_required_roles, updated_at = NOW()
--     FROM ai_intent_approval_action_perm_bak_20261203 b
--    WHERE c.id = b.id AND c.required_permission IS NULL AND c.required_roles IS NULL
-- 回滚会让财务经理等节点处理人重新点预览即 NO_PERMISSION, 只在确认要恢复旧拦截时执行。
--
-- 注意: 本文件不带写意图权限登记标记, 也不出现「required_permission 等号 字面量」的写法 (Python 写意图对照测试
-- test_ai_decision_fix4_write_parity.py 会把那种 UPDATE 当成给本意图登记了权限码)。

CREATE TABLE IF NOT EXISTS ai_intent_approval_action_perm_bak_20261203 (
    id                      VARCHAR(36)  NOT NULL PRIMARY KEY,
    intent_code             VARCHAR(50)  NOT NULL,
    factory_id              VARCHAR(50),
    old_required_permission VARCHAR(64),
    old_required_roles      JSONB,
    backed_up_at            TIMESTAMP    NOT NULL DEFAULT NOW()
);
COMMENT ON TABLE ai_intent_approval_action_perm_bak_20261203 IS
    'V20261202_73 清空审批意图 required_permission / required_roles 前的旧值 (回滚依据, 见迁移头注释); 只增不改';

INSERT INTO ai_intent_approval_action_perm_bak_20261203 (id, intent_code, factory_id, old_required_permission, old_required_roles)
SELECT c.id, c.intent_code, c.factory_id, c.required_permission, c.required_roles::jsonb
FROM ai_intent_configs c
WHERE c.intent_code = 'APPROVAL_ACTION_EXECUTE'
  AND c.deleted_at IS NULL
  AND (NULLIF(BTRIM(c.required_permission), '') IS NOT NULL OR c.required_roles IS NOT NULL)
ON CONFLICT (id) DO NOTHING;

UPDATE ai_intent_configs c
   SET required_permission = NULL,
       required_roles      = NULL,
       updated_at          = NOW()
  FROM ai_intent_approval_action_perm_bak_20261203 b
 WHERE c.id = b.id
   AND c.intent_code = 'APPROVAL_ACTION_EXECUTE'
   AND c.deleted_at IS NULL
   AND (c.required_permission IS NOT NULL OR c.required_roles IS NOT NULL);
