/**
 * 我待审：审批节点标签超长曾盖住「发起人」列。节点文字来自后端流程配置，前端不翻译，
 * 只负责限制在列宽内、超长省略、悬停看全文。
 */
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, it, expect, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import ElementPlus from 'element-plus';

const apiGet = vi.fn();
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', isPlatform: false }) }));
vi.mock('@/api/request', () => ({ get: (...args: unknown[]) => apiGet(...args) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));

import PendingApprovalsWidget from '../PendingApprovalsWidget.vue';

const LONG = '财务总监审批（含跨部门会签与一级一级逐级复核，超出本列宽度的很长节点名称）';
const row = (id: string, label: string | null, nodeId: string | null = null) => ({
  instanceId: id, moduleCode: 'PURCHASE_ORDER', businessEntityId: id, businessSummary: `采购单 ${id}`,
  currentNodeId: nodeId, currentNodeLabel: label, initiatedAt: null, initiatedByUsername: '张三',
});
async function mountWidget(rows: ReturnType<typeof row>[]) {
  apiGet.mockResolvedValue({ success: true, data: { content: rows, totalElements: rows.length, totalPages: 1, page: 1, size: 20 } });
  const wrapper = mount(PendingApprovalsWidget, { global: { plugins: [ElementPlus] } });
  await flushPromises();
  return wrapper;
}
const source = readFileSync(resolve(process.cwd(), 'src/components/dashboard/PendingApprovalsWidget.vue'), 'utf8');

describe('我待审 · 审批节点标签', () => {
  it('超长节点：标签带 title 全文，原文不改写、不翻译', async () => {
    const wrapper = await mountWidget([row('1', LONG)]);
    const tag = wrapper.find('.node-tag');
    expect(tag.exists()).toBe(true);
    expect(tag.attributes('title')).toBe(LONG);
    expect(tag.text()).toBe(LONG);
  });

  it('样式把标签限制在列宽内并省略；列宽比原 140 放宽', () => {
    expect(source).toMatch(/\.node-tag\s*\{[^}]*max-width:\s*100%/);
    expect(source).toMatch(/el-tag__content[^}]*overflow:\s*hidden[^}]*text-overflow:\s*ellipsis[^}]*white-space:\s*nowrap/s);
    const width = Number(/label="审批节点" width="(\d+)"/.exec(source)?.[1]);
    expect(width).toBeGreaterThan(140);
  });

  it('阴性对照：短节点名照常显示，title 即原文；无标签时节点 ID 是角色码就翻中文，翻不出显示「待审批」，绝不露英文码（B523）', async () => {
    const wrapper = await mountWidget([
      row('1', '质检'), row('2', null, 'node_qc'), row('3', null), row('4', null, 'quality_manager'), row('5', 'quality_manager'),
    ]);
    const tags = wrapper.findAll('.node-tag');
    expect(tags.map(tag => tag.text())).toEqual(['质检', '待审批', '待审批', '质量主管', '质量主管']);
    expect(tags.map(tag => tag.attributes('title'))).toEqual(['质检', '待审批', '待审批', '质量主管', '质量主管']);
  });
});
