import { nuxtPilotStubs } from '@/components/compat/testStubs';
import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { defineComponent, h } from 'vue';
import ElementPlus, { ElMessageBox } from 'element-plus';
import {
  crossedDeadline,
  formatBackendTime,
  formatDuration,
  hasPartialExpiry,
  parseBackendTime,
  remainingMinutesAt,
  remainingText,
  timeLimitBlocks,
  timeLimitWarningOf,
  isReviewRecord,
  recordKindText,
} from '@/utils/processTimeLimit';
import type { ProcessTimeLimitStatus } from '@/api/processTimeLimit';
import type { WorkflowPortDescriptor } from '@/api/processSheet';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';

/** 缺口 14 工序时限面板: 断言打在发出去的请求和按钮的有无上。 */
const state = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }));
vi.mock('@/api/request', () => ({
  get: (...args: unknown[]) => state.get(...args),
  post: (...args: unknown[]) => state.post(...args),
}));
import Panel from '../ProcessTimeLimitPanel.vue';

/** 2026-11-04 10:00 东八区。 */
const NOW = Date.UTC(2026, 10, 4, 2, 0, 0);
const ok = (data: unknown) => ({ success: true, data });

function status(extra: Partial<ProcessTimeLimitStatus> = {}): ProcessTimeLimitStatus {
  return {
    targetType: 'RAW_MATERIAL_BATCH', targetId: 'mb-1', batchNumber: 'RM-1', workflowPortId: 'in-1',
    processName: '解冻', limitMinutes: 120, startEvent: 'RAW_OUTBOUND', state: 'OK',
    startAt: '2026-11-04T09:00:00', deadlineAt: '2026-11-04T11:20:00', remainingMinutes: 80, reason: null,
    balance: 50, expiredQuantity: 0, drawableQuantity: 50, unit: 'kg', paused: false, perLot: false,
    ...extra,
  };
}

const port = (timeLimit: WorkflowPortDescriptor['timeLimit']) => ({ workflowPortId: 'in-1', timeLimit }) as WorkflowPortDescriptor;
const coldPort = port({ maxMinutes: 120, startEvent: 'RAW_OUTBOUND', pauseCodes: ['COLD_STORAGE'] });
const plainPort = port({ maxMinutes: 120, startEvent: 'RAW_OUTBOUND', pauseCodes: [] });

function mountPanel(inputPorts: WorkflowPortDescriptor[] = [plainPort]) {
  return mount(Panel, {
    props: { factoryId: 'F-1', planId: 'P-1', processOrder: 2, inputPorts },
    global: {
      plugins: [ElementPlus],
      stubs: {
        ...nuxtPilotStubs,
        CompatTag: defineComponent({
          props: { type: String },
          setup: (props, { slots }) => () => h('span', { 'data-tag-type': props.type }, slots.default?.()),
        }),
      },
    },
  });
}

describe('时限文字', () => {
  it('后端时间按东八区读; 小数秒和空格分隔都能读', () => {
    expect(parseBackendTime('2026-11-04T10:00:00')).toBe(NOW);
    expect(parseBackendTime('2026-11-04T10:00:00.5')).toBe(NOW);
    expect(parseBackendTime('2026-11-04 10:00:00')).toBe(NOW);
    expect(parseBackendTime('')).toBeNull();
    expect(formatBackendTime('2026-11-04T10:00:05.123')).toBe('2026-11-04 10:00');
  });

  it('剩余时间的说法', () => {
    expect(formatDuration(80)).toBe('1 小时 20 分');
    expect(formatDuration(120)).toBe('2 小时');
    expect(remainingText(80)).toBe('还剩 1 小时 20 分');
    expect(remainingText(-35)).toBe('已超时 35 分钟');
    expect(remainingText(0)).toBe('还剩不到 1 分钟');
    expect(remainingText(null)).toBeNull();
  });

  it('按截止时间算; 暂停中用后端读数; 过了 30 秒算超时 1 分钟', () => {
    expect(remainingMinutesAt(status(), NOW)).toBe(80);
    expect(remainingMinutesAt(status({ deadlineAt: '2026-11-04T09:59:30' }), NOW)).toBe(-1);
    expect(remainingMinutesAt(status({ paused: true, deadlineAt: '2026-11-04T09:00:00', remainingMinutes: 40 }), NOW)).toBe(40);
    expect(remainingMinutesAt(status({ deadlineAt: null, remainingMinutes: null }), NOW)).toBeNull();
  });

  it('到点判定只看还在时限内的行', () => {
    expect(crossedDeadline(status({ deadlineAt: '2026-11-04T09:59:00' }), NOW)).toBe(true);
    expect(crossedDeadline(status(), NOW)).toBe(false);
    expect(crossedDeadline(status({ state: 'EXPIRED', deadlineAt: '2026-11-04T09:59:00' }), NOW)).toBe(false);
  });

  it('部分超时: 按笔算且两边都有量才算', () => {
    expect(hasPartialExpiry(status({ perLot: true, expiredQuantity: 10, drawableQuantity: 40 }))).toBe(true);
    expect(hasPartialExpiry(status({ perLot: true, expiredQuantity: 50, drawableQuantity: 0 }))).toBe(false);
    expect(hasPartialExpiry(status({ perLot: false, expiredQuantity: 10, drawableQuantity: 40 }))).toBe(false);
  });

  it('PROTO-Q41 开关: 只有后端明说 false 才是只警告; 旧后端不带字段按拦截', () => {
    expect(timeLimitBlocks(status({ blockOnExceed: false }))).toBe(false);
    expect(timeLimitBlocks(status({ blockOnExceed: true }))).toBe(true);
    expect(timeLimitBlocks(status())).toBe(true);
  });

  it('PROTO-Q41 成功响应里的时限警告: 只认 success + TIME_LIMIT_WARNING', () => {
    expect(timeLimitWarningOf({ success: true, errorCode: 'TIME_LIMIT_WARNING', actionHint: 'W-1 已超时' })).toBe('W-1 已超时');
    expect(timeLimitWarningOf({ success: false, errorCode: 'TIME_LIMIT_WARNING', actionHint: 'x' })).toBeNull();
    expect(timeLimitWarningOf({ success: true, errorCode: 'OTHER', actionHint: 'x' })).toBeNull();
    expect(timeLimitWarningOf({ success: true, errorCode: 'TIME_LIMIT_WARNING', actionHint: '  ' })).toBeNull();
    expect(timeLimitWarningOf(null)).toBeNull();
  });

  it('PROTO-Q41 复盘记录: 只警告档两类才算, 被拦的原有记录 (含旧后端不带字段) 不算', () => {
    expect(isReviewRecord({ recordKind: 'WARN_EXCEEDED' })).toBe(true);
    expect(isReviewRecord({ recordKind: 'WARN_START_MISSING' })).toBe(true);
    expect(isReviewRecord({ recordKind: 'BLOCKED' })).toBe(false);
    expect(isReviewRecord({})).toBe(false);
    expect(recordKindText({ recordKind: 'WARN_START_MISSING' })).toContain('没登记开始解冻');
    expect(recordKindText({ recordKind: 'BLOCKED' })).toBeNull();
  });
});

describe('ProcessTimeLimitPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.useFakeTimers({ now: NOW, toFake: ['Date', 'setInterval', 'clearInterval'] });
    state.post.mockResolvedValue(ok({ id: 7 }));
  });
  afterEach(() => {
    vi.useRealTimers();
    setExplicitLocale('zh-CN');
  });

  it.each([
    ['EXPIRED', '已超时', '已超时'],
    ['START_MISSING', '未登记开始解冻', '要先登记解冻'],
  ] as const)('%s 的警告档与硬拦截标签各自对应后端开关', async (stateCode, warningLabel, blockingLabel) => {
    setExplicitLocale('zh-CN');
    state.get.mockResolvedValue(ok([
      status({ state: stateCode, blockOnExceed: false }),
      status({ state: stateCode, blockOnExceed: true, targetId: 'mb-2' }),
    ]));
    const wrapper = mountPanel();
    await flushPromises();
    const [warning, blocking] = wrapper.findAll('[data-testid="time-limit-state"]');
    expect(warning.attributes('data-tag-type')).toBe('warning');
    expect(warning.text()).toBe(warningLabel);
    expect(blocking.attributes('data-tag-type')).toBe('danger');
    expect(blocking.text()).toBe(blockingLabel);
    wrapper.unmount();
  });

  it('这道工序没有状态: 整块不显示', async () => {
    state.get.mockResolvedValue(ok([]));
    const wrapper = mountPanel();
    await flushPromises();
    expect(state.get).toHaveBeenCalledWith(
      '/F-1/process-time-limits/plans/P-1',
      expect.objectContaining({ params: { processOrder: 2 } }),
    );
    expect(wrapper.find('[data-testid="process-time-limit-panel"]').exists()).toBe(false);
  });

  it('缺口 16: 计划归属判不出时, 原料照常列出并说明在制品为什么没列', async () => {
    const notice = '本计划缺客户信息，无法判定在制品归属（代工计划 P-1 缺少客户归属）：在制品和半成品暂不列出，原料照常显示。';
    state.get.mockResolvedValue({ success: true, data: [status()], message: notice, severity: 'WARNING' });
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.find('[data-testid="time-limit-owner-notice"]').text()).toBe(notice);
    expect(wrapper.findAll('[data-testid="time-limit-row"]')).toHaveLength(1);
  });

  it('缺口 16: 只有提示没有行也显示整块; 普通成功的 message 不当提示', async () => {
    state.get.mockResolvedValue({ success: true, data: [], message: '本计划缺客户信息…', severity: 'WARNING' });
    const onlyNotice = mountPanel();
    await flushPromises();
    expect(onlyNotice.find('[data-testid="time-limit-owner-notice"]').exists()).toBe(true);

    state.get.mockResolvedValue({ success: true, data: [status()], message: '操作成功' });
    const normal = mountPanel();
    await flushPromises();
    expect(normal.find('[data-testid="time-limit-owner-notice"]').exists()).toBe(false);
    expect(normal.findAll('[data-testid="time-limit-row"]')).toHaveLength(1);
  });

  it('读失败: 就地说明, 不假装没有时限', async () => {
    state.get.mockRejectedValue(new Error('boom'));
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.find('[data-testid="time-limit-load-failed"]').exists()).toBe(true);
  });

  it('显示剩余时间, 每分钟本地重算', async () => {
    state.get.mockResolvedValue(ok([status()]));
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.get('[data-testid="time-limit-remaining"]').text()).toBe('还剩 1 小时 20 分');
    vi.advanceTimersByTime(60_000);
    await flushPromises();
    expect(wrapper.get('[data-testid="time-limit-remaining"]').text()).toBe('还剩 1 小时 19 分');
    expect(state.get).toHaveBeenCalledTimes(1);
  });

  it('到点重新问后端一次, 不每分钟都问', async () => {
    state.get.mockResolvedValue(ok([status({ deadlineAt: '2026-11-04T10:00:30' })]));
    mountPanel();
    await flushPromises();
    vi.advanceTimersByTime(60_000);
    await flushPromises();
    expect(state.get).toHaveBeenCalledTimes(2);
    vi.advanceTimersByTime(60_000);
    await flushPromises();
    expect(state.get).toHaveBeenCalledTimes(2);
  });

  it('按笔部分超时: 写清可领和已超时', async () => {
    state.get.mockResolvedValue(ok([status({
      state: 'EXPIRED', perLot: true, expiredQuantity: 15, drawableQuantity: 35,
    })]));
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.get('[data-testid="time-limit-partial"]').text()).toBe('可领 35 kg，已超时 15 kg');
  });

  it('PROTO-Q41 只警告档的按笔部分超时: 不说「可领」, 说明都能投料', async () => {
    state.get.mockResolvedValue(ok([status({
      state: 'EXPIRED', perLot: true, expiredQuantity: 15, drawableQuantity: 35, blockOnExceed: false,
    })]));
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.get('[data-testid="time-limit-partial"]').text())
      .toBe('未超时 35 kg，已超时 15 kg（本厂只警告，都能投料）');
  });

  it('要登记解冻: 确认后发 START/THAW, 然后刷新', async () => {
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never);
    state.get.mockResolvedValue(ok([status({
      state: 'START_MISSING', deadlineAt: null, remainingMinutes: null, reason: '还没有登记开始解冻，不能投料',
    })]));
    const wrapper = mountPanel();
    await flushPromises();
    await wrapper.get('[data-testid="time-limit-start-thaw"]').trigger('click');
    await flushPromises();
    expect(confirm.mock.calls[0][1]).toBe('开始解冻 — RM-1');
    expect(state.post).toHaveBeenCalledWith('/F-1/process-time-limits/marks', {
      targetType: 'RAW_MATERIAL_BATCH', targetId: 'mb-1', kind: 'START', code: 'THAW',
    });
    expect(state.get).toHaveBeenCalledTimes(2);
  });

  it('解冻确认框点取消: 不发登记', async () => {
    vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel');
    state.get.mockResolvedValue(ok([status({ state: 'START_MISSING', deadlineAt: null, remainingMinutes: null })]));
    const wrapper = mountPanel();
    await flushPromises();
    await wrapper.get('[data-testid="time-limit-start-thaw"]').trigger('click');
    await flushPromises();
    expect(state.post).not.toHaveBeenCalled();
  });

  it('端口没配 pauseCodes: 没有冷藏按钮', async () => {
    state.get.mockResolvedValue(ok([status()]));
    const wrapper = mountPanel([plainPort]);
    await flushPromises();
    expect(wrapper.find('[data-testid="time-limit-start-cold"]').exists()).toBe(false);
  });

  it('结束冷藏用后端状态带回的登记 id (刷新页面后也能结束)', async () => {
    state.get.mockResolvedValueOnce(ok([status()]));
    state.get.mockResolvedValue(ok([status({ paused: true, reason: '冷藏暂停中，暂不计时', pauseMarkId: 7 })]));
    const wrapper = mountPanel([coldPort]);
    await flushPromises();
    await wrapper.get('[data-testid="time-limit-start-cold"]').trigger('click');
    await flushPromises();
    expect(state.post).toHaveBeenCalledWith('/F-1/process-time-limits/marks', {
      targetType: 'RAW_MATERIAL_BATCH', targetId: 'mb-1', kind: 'PAUSE', code: 'COLD_STORAGE',
    });
    await wrapper.get('[data-testid="time-limit-end-cold"]').trigger('click');
    await flushPromises();
    expect(state.post).toHaveBeenLastCalledWith('/F-1/process-time-limits/marks/7/end');
  });

  it('别处开始的冷藏: 打开页面就能结束', async () => {
    state.get.mockResolvedValue(ok([status({ paused: true, pauseMarkId: 9 })]));
    const wrapper = mountPanel([coldPort]);
    await flushPromises();
    await wrapper.get('[data-testid="time-limit-end-cold"]').trigger('click');
    await flushPromises();
    expect(state.post).toHaveBeenLastCalledWith('/F-1/process-time-limits/marks/9/end');
  });
  it('A13 补登实际开始时间: 没填原因不能登记; 填了发 startedAt + backfillReason (不是现在)', async () => {
    state.get.mockResolvedValue(ok([status({
      state: 'START_MISSING', deadlineAt: null, remainingMinutes: null, reason: '还没有登记开始解冻，不能投料',
    })]));
    const wrapper = mountPanel();
    await flushPromises();
    await wrapper.get('[data-testid="time-limit-backfill-thaw"]').trigger('click');
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      backfillAt: string; backfillReason: string; backfillDisabledReason: string; submitBackfill: () => Promise<void>;
    };
    vm.backfillAt = '2026-11-04T06:00:00';
    await flushPromises();
    expect(vm.backfillDisabledReason).toBe('请填写补登原因');
    await vm.submitBackfill();
    expect(state.post).not.toHaveBeenCalled();

    vm.backfillReason = '早班 6 点开始解冻，忘了登记';
    await flushPromises();
    expect(vm.backfillDisabledReason).toBe('');
    await vm.submitBackfill();
    await flushPromises();
    expect(state.post).toHaveBeenCalledWith('/F-1/process-time-limits/marks', {
      targetType: 'RAW_MATERIAL_BATCH', targetId: 'mb-1', kind: 'START', code: 'THAW',
      startedAt: '2026-11-04T06:00:00', backfillReason: '早班 6 点开始解冻，忘了登记',
    });
  });

  it('A13 阴性对照: 未来时间不能补登; 不在待登记状态的行没有补登入口', async () => {
    state.get.mockResolvedValue(ok([status({
      state: 'START_MISSING', deadlineAt: null, remainingMinutes: null, reason: '还没有登记开始解冻，不能投料',
    }), status({ targetId: 'mb-2', batchNumber: 'RM-2' })]));
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.findAll('[data-testid="time-limit-backfill-thaw"]')).toHaveLength(1);
    await wrapper.get('[data-testid="time-limit-backfill-thaw"]').trigger('click');
    const vm = wrapper.vm as unknown as { backfillAt: string; backfillReason: string; backfillDisabledReason: string };
    vm.backfillAt = '2026-11-04T12:00:00';
    vm.backfillReason = 'x';
    await flushPromises();
    expect(vm.backfillDisabledReason).toBe('开始时间不能晚于现在');
  });

  it('B323 强制放行: 拦截档缺起算时间才有入口; 没填原因不发请求; 填了带原因与端口、计划发出去', async () => {
    const missing = status({
      targetType: 'SEMI_FINISHED', targetId: '42', batchNumber: 'RW-1', workflowPortId: 'in-1',
      state: 'START_MISSING', deadlineAt: null, remainingMinutes: null, blockOnExceed: true,
      reason: '找不到回料原生产批次的开工时间',
    });
    state.get.mockResolvedValue(ok([missing, status({ targetId: 'mb-2', batchNumber: 'RM-2', blockOnExceed: true })]));
    state.post.mockResolvedValue(ok({ id: 9, recordKind: 'FORCED_START_MISSING' }));
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.findAll('[data-testid="time-limit-force-release"]')).toHaveLength(1);
    await wrapper.get('[data-testid="time-limit-force-release"]').trigger('click');
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      forceReason: string; forceDisabledReason: string; submitForceRelease: () => Promise<void>;
    };
    expect(vm.forceDisabledReason).toBe('请填写强制放行原因');
    vm.forceReason = '   ';
    await flushPromises();
    expect(vm.forceDisabledReason).toBe('请填写强制放行原因');
    await vm.submitForceRelease();
    expect(state.post).not.toHaveBeenCalled();

    vm.forceReason = '  原批纸质记录 08:00 开工，班长确认  ';
    await flushPromises();
    expect(vm.forceDisabledReason).toBe('');
    const reloadsBefore = state.get.mock.calls.length;
    await vm.submitForceRelease();
    await flushPromises();
    expect(state.post).toHaveBeenCalledTimes(1);
    expect(state.post).toHaveBeenCalledWith('/F-1/process-time-limits/start-missing/force-release', {
      targetType: 'SEMI_FINISHED', targetId: '42', workflowPortId: 'in-1', planId: 'P-1',
      reason: '原批纸质记录 08:00 开工，班长确认',
    });
    expect(state.get.mock.calls.length).toBeGreaterThan(reloadsBefore);
    wrapper.unmount();
  });

  it('B323 强制放行阴性对照: 只警告档、没超时的行、缺端口的行都没有入口', async () => {
    state.get.mockResolvedValue(ok([
      status({ targetId: 'w-1', batchNumber: 'W-1', state: 'START_MISSING', deadlineAt: null, remainingMinutes: null,
        blockOnExceed: false }),
      status({ targetId: 'o-1', batchNumber: 'O-1', state: 'EXPIRED', blockOnExceed: true }),
      status({ targetId: 'n-1', batchNumber: 'N-1', state: 'START_MISSING', deadlineAt: null, remainingMinutes: null,
        blockOnExceed: true, workflowPortId: null }),
    ]));
    const wrapper = mountPanel();
    await flushPromises();
    expect(wrapper.findAll('[data-testid="time-limit-row"]')).toHaveLength(3);
    expect(wrapper.findAll('[data-testid="time-limit-force-release"]')).toHaveLength(0);
    wrapper.unmount();
  });

  it.each([
    ['开始解冻时忘了当场登记', 0],
    ['交接班漏登', 1],
    ['设备或网络故障当时登记不了', 2],
  ] as const)('it-IT submits the original reason %s', async (original, index) => {
    await loadLocaleModule('production');
    setExplicitLocale('it-IT');
    state.get.mockResolvedValue(ok([status({ state: 'START_MISSING', deadlineAt: null, remainingMinutes: null })]));
    const wrapper = mountPanel();
    await flushPromises();
    await wrapper.get('[data-testid="time-limit-backfill-thaw"]').trigger('click');
    const vm = wrapper.vm as unknown as {
      backfillAt: string;
      backfillReason: string;
      backfillReasons: { label: string; value: string }[];
      submitBackfill: () => Promise<void>;
    };
    const option = vm.backfillReasons[index]!;
    expect(option.label).not.toMatch(/\p{Script=Han}/u);
    vm.backfillAt = '2026-11-04T06:00:00';
    vm.backfillReason = option.value;
    await vm.submitBackfill();
    expect(state.post).toHaveBeenCalledWith('/F-1/process-time-limits/marks', expect.objectContaining({
      backfillReason: original,
      startedAt: '2026-11-04T06:00:00',
    }));
    wrapper.unmount();
  });
});
