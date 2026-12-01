/**
 * QC-HOLD-SCOPE-CONFIG-1201: 业务阈值页「质量」分类下的「关键控制点偏离扣留范围」卡片。
 * - 读: 显示后端生效值, 「系统默认」标在默认那一项;
 * - 写: 只经卡片 PUT /quality-hold-settings (后端与建厂 AI 同一个写入口), 通用表里不再出现这个 key;
 * - 无写权限: 不出保存按钮, 单选禁用。
 */
import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import ElementPlus from 'element-plus';

const harness = vi.hoisted(() => ({
  getQualityHoldSettings: vi.fn(),
  updateQualityHoldSettings: vi.fn(),
}));

vi.mock('@/api/qualityHoldSettings', () => ({
  getQualityHoldSettings: harness.getQualityHoldSettings,
  updateQualityHoldSettings: harness.updateQualityHoldSettings,
}));

import QualityHoldScopeSettings from '../QualityHoldScopeSettings.vue';
import { DEDICATED_CARD_KEYS } from '../dedicatedKeys';

function settings(value: 'WHOLE_PLAN' | 'AFFECTED_BATCH_ONLY') {
  return {
    ccpDeviationHoldScope: value,
    ccpDeviationHoldScopeOptions: ['WHOLE_PLAN', 'AFFECTED_BATCH_ONLY'],
    ccpDeviationHoldScopeDefault: 'WHOLE_PLAN',
  };
}

function mountCard(canWrite: boolean) {
  return mount(QualityHoldScopeSettings, {
    props: { factoryId: 'F006', canWrite },
    global: { plugins: [ElementPlus] },
  });
}

describe('QualityHoldScopeSettings', () => {
  beforeEach(() => {
    harness.getQualityHoldSettings.mockReset();
    harness.updateQualityHoldSettings.mockReset();
  });

  it('shows the effective value and marks the system default option', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('WHOLE_PLAN'));
    const w = mountCard(true);
    await flushPromises();
    expect(harness.getQualityHoldSettings).toHaveBeenCalledWith('F006');
    const whole = w.get('[data-testid="hold-scope-WHOLE_PLAN"]');
    expect(whole.classes()).toContain('is-checked');
    expect(whole.text()).toContain('整个计划的货都扣下待检');
    expect(whole.text()).toContain('系统默认');
    expect(w.get('[data-testid="hold-scope-AFFECTED_BATCH_ONLY"]').text()).not.toContain('系统默认');
    // 没改动时不能保存
    expect(w.get('[data-testid="hold-scope-save"]').attributes('disabled')).toBeDefined();
  });

  it('saves the chosen option through the dedicated endpoint only', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('WHOLE_PLAN'));
    harness.updateQualityHoldSettings.mockResolvedValue(settings('AFFECTED_BATCH_ONLY'));
    const w = mountCard(true);
    await flushPromises();
    await w.get('[data-testid="hold-scope-AFFECTED_BATCH_ONLY"] input').setValue(true);
    expect(w.text()).toContain('查不清来源的货仍会扣下待检');
    await w.get('[data-testid="hold-scope-save"]').trigger('click');
    await flushPromises();
    expect(harness.updateQualityHoldSettings).toHaveBeenCalledTimes(1);
    expect(harness.updateQualityHoldSettings).toHaveBeenCalledWith('F006', 'AFFECTED_BATCH_ONLY');
    expect(w.get('[data-testid="hold-scope-AFFECTED_BATCH_ONLY"]').classes()).toContain('is-checked');
  });

  it('without write permission shows no save button and never writes', async () => {
    harness.getQualityHoldSettings.mockResolvedValue(settings('AFFECTED_BATCH_ONLY'));
    const w = mountCard(false);
    await flushPromises();
    expect(w.find('[data-testid="hold-scope-save"]').exists()).toBe(false);
    expect(w.text()).toContain('只有工厂超级管理员或权限管理员能修改');
    expect(harness.updateQualityHoldSettings).not.toHaveBeenCalled();
  });

  it('the switch key is hidden from the generic threshold table', () => {
    expect(DEDICATED_CARD_KEYS.has('quality.ccp_deviation.hold_scope')).toBe(true);
  });
});
