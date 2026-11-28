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

  it('warns when consecutive daily snapshot payloads are identical', () => {
    expect(mountCard({ repeatedSnapshot: true, latestReportDate: '2026-11-24' }).text()).toContain('连续两天快照内容相同');
    expect(mountCard({ repeatedSnapshot: false, latestReportDate: '2026-11-24' }).text()).not.toContain('连续两天快照内容相同');
  });

  it('reports missing and sparse days from actual counts and leaves complete periods quiet', () => {
    const history = Array.from({ length: 14 }, (_, i) => ({ date: `2026-11-${String(i + 1).padStart(2, '0')}`, count: 20 }));
    const counts = [...history, ...[15, 16, 17, 18, 19, 20, 21].map(day => ({ date: `2026-11-${day}`, count: 20 }))];
    expect(mountCard({ weekEnd: '2026-11-21', latestReportDate: '2026-11-21', dailyReportCounts: counts }).findAll('[role="status"]')).toHaveLength(0);
    const card = mountCard({ weekEnd: '2026-11-21', latestReportDate: '2026-11-21', dailyReportCounts: counts.filter(row => row.date !== '2026-11-19').map(row => row.date === '2026-11-20' ? { ...row, count: 2 } : row) });
    expect(card.get('[role="status"]').text()).toContain('2026-11-19 没有报工');
    expect(card.get('[role="status"]').text()).toContain('2026-11-20 报工偏少');
  });

  it('warns for the observed November 21–27 Blacklake reporting gap', () => {
    const observed = [41, 30, 45, 41, 43, 51, 28, 40, 23, 53, 34, 31, 24, 19];
    const dailyReportCounts = observed.map((count, i) => ({ date: `2026-11-${String(i + 7).padStart(2, '0')}`, count }));
    dailyReportCounts.push({ date: '2026-11-24', count: 4 }, { date: '2026-11-26', count: 2 });
    const card = mountCard({ weekEnd: '2026-11-27', latestReportDate: '2026-11-26', dailyReportCounts });
    const message = card.get('[role="status"]').text();
    for (const day of ['2026-11-21', '2026-11-22', '2026-11-23', '2026-11-25', '2026-11-27', '2026-11-24', '2026-11-26']) expect(message).toContain(day);
  });

  it('B524: days from the snapshot collection date on are 尚未同步, not 没有报工', () => {
    const history = Array.from({ length: 14 }, (_, i) => ({ date: `2026-11-${String(i + 12).padStart(2, '0')}`, count: 20 }));
    // 采集于北京时间 11-26 02:00（UTC 仍是 11-25），11-26 起的报工还没同步进来
    const card = mountCard({
      snapshotCollectedAt: '2026-11-25T18:00:00Z', weekEnd: '2026-11-28', latestReportDate: '2026-11-27',
      dailyReportCounts: history,
    });
    const message = card.get('[role="status"]').text();
    expect(message).toContain('2026-11-26, 2026-11-27, 2026-11-28 尚未同步');
    expect(message).not.toContain('没有报工');

    // 已同步的日子没有行（GROUP BY 不出 0 行）才算没有报工
    const gap = mountCard({
      snapshotCollectedAt: '2026-11-25T18:00:00Z', weekEnd: '2026-11-28', latestReportDate: '2026-11-27',
      dailyReportCounts: history.filter(row => row.date !== '2026-11-23'),
    }).get('[role="status"]').text();
    expect(gap).toContain('2026-11-23 没有报工');
    expect(gap).toContain('2026-11-26, 2026-11-27, 2026-11-28 尚未同步');
  });

  it('warns on an old business date even when the snapshot and current week are fresh', () => {
    const card = mountCard({ latestReportDate: '2026-11-24', weekEnd: '2026-11-27', weekOutput: output });
    expect(card.get('[role="status"]').text()).toBe('数据未更新');
  });

  it('does not warn for yesterday or a missing report date', () => {
    expect(mountCard({ latestReportDate: '2026-11-25', weekEnd: '2026-11-27' }).find('[role="status"]').exists()).toBe(false);
    expect(mountCard({ latestReportDate: '2026-11-24', latestActivityDate: '2026-11-26', weekEnd: '2026-11-27' }).find('[role="status"]').exists()).toBe(false);
    expect(mountCard({ latestReportDate: null }).find('[role="status"]').exists()).toBe(false);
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
    expect(card.find('p.snapshot.stale').exists()).toBe(false);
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
