import { shallowMount } from '@vue/test-utils';
import { beforeEach, describe, expect, it } from 'vitest';
import type { ExternalProductionOverview } from '@/api/smartbi/factoryGold';
import { i18n } from '@/i18n';
import BlacklakeProductionOverview from '../BlacklakeProductionOverview.vue';

const weekStart = '2026-11-23';
const previousReportDate = '2026-11-17';
const output = [{ unit: 'kg', quantity: 120 }];
const noReports = '暂无成品入库报工';
const noReportsThisWeek = `本周暂无成品入库报工，最近一次是 ${previousReportDate}`;

function mountCard(overrides: Partial<ExternalProductionOverview> = {}) {
  return shallowMount(BlacklakeProductionOverview, {
    props: {
      data: {
        sourceSystem: 'blacklake',
        sourceLabel: '黑湖',
        snapshotCollectedAt: '2026-11-24T08:00:00+08:00',
        stale: false,
        latestReportDate: previousReportDate,
        latestOutput: output,
        weekOutput: [],
        weekStart,
        weekEnd: '2026-11-24',
        ...overrides,
      },
      cost: null,
      error: '',
      costError: '',
      costLoading: false,
    },
    global: {
      stubs: {
        UCard: { template: '<section><slot name="header" /><slot /></section>' },
        UButton: true,
      },
    },
  });
}

describe('BlacklakeProductionOverview finished goods reports', () => {
  beforeEach(() => {
    i18n.global.locale.value = 'zh-CN';
  });

  it('does not show a note when the weekly rollup contains finished goods receipts', () => {
    const card = mountCard({ weekOutput: output, stale: true });

    expect(card.findAll('.production-metrics dd')[1].text()).toBe('120 kg');
    expect(card.find('.report-note').exists()).toBe(false);
    expect(card.find('.snapshot.stale').exists()).toBe(true);
  });

  it('shows the last report date when this week is empty even if the snapshot is fresh', () => {
    const card = mountCard();
    const note = card.get('.report-note');

    expect(note.text()).toBe(noReportsThisWeek);
    expect(note.attributes('role')).toBeUndefined();
    expect(card.find('.snapshot.stale').exists()).toBe(false);
  });

  it('shows the undated message when the last report date is missing', () => {
    const card = mountCard({ latestReportDate: null, latestOutput: [] });

    expect(card.get('.report-note').text()).toBe(noReports);
  });

  it('includes a report dated on Monday in the current week', () => {
    const card = mountCard({ latestReportDate: weekStart });

    expect(card.find('.report-note').exists()).toBe(false);
  });

  it('uses the Beijing week even when Monday in Beijing is still Sunday in UTC−8', () => {
    const collectedAt = '2026-11-23T00:30:00+08:00';
    if (process.env.TZ === 'Etc/GMT+8') {
      expect(new Date(collectedAt).getTimezoneOffset()).toBe(480);
      expect(new Date(collectedAt).getDay()).toBe(0);
    }

    const card = mountCard({ latestReportDate: '2026-11-22', weekEnd: weekStart, snapshotCollectedAt: collectedAt });

    expect(card.get('.report-note').text()).toBe('本周暂无成品入库报工，最近一次是 2026-11-22');
  });
});
