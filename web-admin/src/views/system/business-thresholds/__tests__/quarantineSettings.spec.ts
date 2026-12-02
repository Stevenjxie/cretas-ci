/**
 * QC-F4-QUARANTINE-WH-1202: 业务阈值页「质量」分类下的「扣着的成品挪不挪进隔离仓」卡片。
 * - 读: 显示后端生效模式, 「系统默认」标在 BLOCK; 未指定隔离仓时明说「未设置隔离仓，未移库」;
 * - 写: 只经 PUT /quality-hold-settings (后端与建厂 AI 同一个写入口), 只带改动的项;
 * - 取消隔离仓发 null, 不替工厂挑仓;
 * - 无写权限: 不出保存按钮, 从不写。
 */
import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import ElementPlus from 'element-plus';

const harness = vi.hoisted(() => ({
  getQualityHoldSettings: vi.fn(),
  updateQuarantineSettings: vi.fn(),
  listWarehouses: vi.fn(),
}));

vi.mock('@/api/qualityHoldSettings', () => ({
  getQualityHoldSettings: harness.getQualityHoldSettings,
  updateQuarantineSettings: harness.updateQuarantineSettings,
}));
vi.mock('@/api/factoryWarehouse', () => ({
  listWarehouses: harness.listWarehouses,
}));

import QuarantineSettings from '../QuarantineSettings.vue';
import { DEDICATED_CARD_KEYS } from '../dedicatedKeys';

type Mode = 'BLOCK' | 'INHERIT_AND_ALLOW' | 'QUARANTINE_CHANNEL';

function settings(mode: Mode, warehouseId: string | null) {
  return {
    ccpDeviationHoldScope: 'WHOLE_PLAN',
    ccpDeviationHoldScopeOptions: ['WHOLE_PLAN', 'AFFECTED_BATCH_ONLY'],
    ccpDeviationHoldScopeDefault: 'WHOLE_PLAN',
    quarantineMoveMode: mode,
    quarantineMoveModeOptions: ['BLOCK', 'INHERIT_AND_ALLOW', 'QUARANTINE_CHANNEL'],
    quarantineMoveModeDefault: 'BLOCK',
    quarantineWarehouseId: warehouseId,
    quarantineWarehouseName: warehouseId ? '隔离仓' : null,
  };
}

const WAREHOUSES = {
  success: true,
  data: [
    { id: 'wh-q', factoryId: 'F006', code: 'WH-QRT', name: '隔离仓', type: 'QC', isActive: true },
    { id: 'wh-f', factoryId: 'F006', code: 'WH-FG', name: '成品仓', type: 'FINISHED', isActive: true },
    { id: 'wh-off', factoryId: 'F006', code: 'WH-OFF', name: '停用仓', type: 'TEMP', isActive: false },
  ],
};

function mountCard(canWrite: boolean) {
  return mount(QuarantineSettings, {
    props: { factoryId: 'F006', canWrite },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  });
}

describe('QuarantineSettings', () => {
  beforeEach(() => {
    harness.getQualityHoldSettings.mockReset();
    harness.updateQuarantineSettings.mockReset();
    harness.listWarehouses.mockReset();
    harness.listWarehouses.mockResolvedValue(WAREHOUSES);
  });

  it('shows the effective mode, marks BLOCK as system default, and says nothing is moved when no quarantine warehouse is set', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('BLOCK', null));
    const w = mountCard(true);
    await flushPromises();
    expect(harness.getQualityHoldSettings).toHaveBeenCalledWith('F006');
    expect(harness.listWarehouses).toHaveBeenCalledWith('F006');
    const block = w.get('[data-testid="quarantine-mode-BLOCK"]');
    expect(block.classes()).toContain('is-checked');
    expect(block.text()).toContain('系统默认');
    expect(w.get('[data-testid="quarantine-mode-QUARANTINE_CHANNEL"]').text()).not.toContain('系统默认');
    expect(w.get('[data-testid="quarantine-not-set"]').text()).toContain('未设置隔离仓，未移库');
    expect(w.get('[data-testid="quarantine-save"]').attributes('disabled')).toBeDefined();
    w.unmount();
  });

  it('saves only the changed mode through the dedicated endpoint', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('BLOCK', 'wh-q'));
    harness.updateQuarantineSettings.mockResolvedValue(settings('QUARANTINE_CHANNEL', 'wh-q'));
    const w = mountCard(true);
    await flushPromises();
    expect(w.find('[data-testid="quarantine-not-set"]').exists()).toBe(false);
    await w.get('[data-testid="quarantine-mode-QUARANTINE_CHANNEL"] input').setValue(true);
    await w.get('[data-testid="quarantine-save"]').trigger('click');
    await flushPromises();
    expect(harness.updateQuarantineSettings).toHaveBeenCalledTimes(1);
    expect(harness.updateQuarantineSettings).toHaveBeenCalledWith('F006', { quarantineMoveMode: 'QUARANTINE_CHANNEL' });
    expect(w.get('[data-testid="quarantine-mode-QUARANTINE_CHANNEL"]').classes()).toContain('is-checked');
    w.unmount();
  });

  it('clearing the quarantine warehouse sends null and never picks one', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('INHERIT_AND_ALLOW', 'wh-q'));
    harness.updateQuarantineSettings.mockResolvedValue(settings('INHERIT_AND_ALLOW', null));
    const w = mountCard(true);
    await flushPromises();
    const select = w.findComponent({ name: 'ElSelect' });
    select.vm.$emit('update:modelValue', null);
    await flushPromises();
    await w.get('[data-testid="quarantine-save"]').trigger('click');
    await flushPromises();
    expect(harness.updateQuarantineSettings).toHaveBeenCalledWith('F006', { quarantineWarehouseId: null });
    expect(w.get('[data-testid="quarantine-not-set"]').text()).toContain('未设置隔离仓，未移库');
    w.unmount();
  });

  it('only active warehouses of this factory are offered', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('BLOCK', null));
    const w = mountCard(true);
    await flushPromises();
    const options = w.findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'));
    expect(options).toEqual(['wh-q', 'wh-f']);
    w.unmount();
  });

  it('without write permission shows no save button and never writes', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('INHERIT_AND_ALLOW', 'wh-q'));
    const w = mountCard(false);
    await flushPromises();
    expect(w.find('[data-testid="quarantine-save"]').exists()).toBe(false);
    expect(w.text()).toContain('只有工厂超级管理员或权限管理员能修改');
    expect(harness.updateQuarantineSettings).not.toHaveBeenCalled();
    w.unmount();
  });

  it('the mode key is hidden from the generic threshold table', () => {
    expect(DEDICATED_CARD_KEYS.has('quality.hold.quarantine_move_mode')).toBe(true);
    expect(DEDICATED_CARD_KEYS.has('quality.ccp_deviation.hold_scope')).toBe(true);
  });
});
