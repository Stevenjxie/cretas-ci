import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import zhProduction from '../../../../../locales/zh-CN/production.json';

const source = readFileSync(
  resolve(import.meta.dirname, '../ProductProcessWorkflowEditor.vue'),
  'utf8',
);
const apiSource = readFileSync(
  resolve(import.meta.dirname, '../workflowApi.ts'),
  'utf8',
);

describe('Workflow 自动分叉与历史预览编辑闸', () => {
  it('用户只管理当前配置，生产历史由真实报工自动形成', () => {
    expect(source).toContain("const saveActionLabel = computed(() => workflowText('production.workflow_apply.save_label'))");
    expect(zhProduction['production.workflow_apply.save_label']).toBe('保存当前配置');
    expect(source).toMatch(/publishActionCompleted\.value\s*\?\s*workflowText\('production\.workflow_apply\.applied'\)\s*:\s*workflowText\('production\.workflow_apply\.apply'\)/);
    expect(source).toContain("workflowText('production.workflow_apply.update_plan_behavior')");
    expect(zhProduction['production.workflow_apply.update_plan_behavior']).toContain('不需要另存版本');
    expect(source).not.toContain('>另存独立版本</el-button>');
    expect(source).not.toContain('data-testid="snapshot-workflow"');
    expect(apiSource).not.toContain('snapshotProductProcessWorkflow');
    expect(apiSource).not.toContain('/snapshot');
    expect(zhProduction['production.workflow_apply.update_plan_behavior']).toContain('已经报工的计划保留旧配置并进入生产版本记录');
  });

  it('历史预览才关闭编辑，草稿入口仍统一由 canEdit 控制', () => {
    expect(source).toContain('&& previewingVersion.value === null');
    expect(source).toContain(':nodes-draggable="canEdit"');
    expect(source).toContain(':nodes-connectable="canEdit"');
    // 2026-09-01: 这里原来钉的是**挂载点个数**(4) —— 那是实现细节, 不是被守的行为。
    // 特殊产出多挂了一次 WorkflowMaterialNode, 数就变成 5, 而权限一点没松。
    // 改成钉真正的性质: **每一个** can-write 绑定都必须绑 canEdit, 一个例外都不许有。
    const canWriteBindings = source.match(/:can-write="[^"]*"/g) ?? [];
    expect(canWriteBindings.length).toBeGreaterThanOrEqual(4);
    expect(canWriteBindings.every((binding) => binding === ':can-write="canEdit"')).toBe(true);
    // 阴性对照: 绝不许出现写死放行的绑定。
    expect(source).not.toContain(':can-write="true"');
    expect(source).toContain('function restorePreviewAsDraft');
  });

  it('恢复历史版本先读取当前 envelope，再只替换历史图内容', () => {
    expect(source).toContain('const current = await getProductProcessWorkflow(identity.factoryId, identity.productTypeId)');
    expect(source).toContain('...toPlainWorkflowValue(current.data)');
    expect(source).toContain('nodes: historicalGraph.nodes');
    expect(source).toContain('previewingVersion.value = null');
  });

  it('保存响应如实提示服务端是否自动分叉', () => {
    expect(source).toContain('response.data.autoForked');
    expect(source).toContain("workflowText('production.workflow_apply.saved_fork', { version: response.data.forkedFromVersion ?? '?' })");
    expect(zhProduction['production.workflow_apply.saved_fork']).toContain('正在报工的旧配置 v{version} 已自动保留');
  });

  it('更新生效后展示计划改绑结果，版本记录展示绑定计划', () => {
    expect(source).toContain('response.data.planRebind');
    expect(source).toContain("workflowText('production.workflow_apply.plans_updated', { count: planRebind.reboundPlanCount })");
    expect(source).toContain("workflowText('production.workflow_apply.plans_preserved', { count: planRebind.preservedStartedPlanCount })");
    expect(zhProduction['production.workflow_apply.plans_updated']).toContain('{count} 个未报工计划已同步更新');
    expect(zhProduction['production.workflow_apply.plans_preserved']).toContain('{count} 个已报工计划保留旧版');
    expect(source).toContain('v.productionPlans');
    expect(source).toContain('已开始报工 · 固定此版本');
  });

  it('停用失败必须把后端业务原因展示给操作者', () => {
    expect(source).toContain("ElMessage.error(workflowErrorMessage(error, workflowText('production.workflow_apply.deactivate_failed')))");
    expect(zhProduction['production.workflow_apply.deactivate_failed']).toBe('Workflow 停用失败，请稍后重试');
    expect(source).toContain('responseData?.message');
    expect(source).toContain('responseData?.actionHint');
  });
});
