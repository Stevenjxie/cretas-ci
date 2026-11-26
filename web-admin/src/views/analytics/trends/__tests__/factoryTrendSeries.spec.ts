import { describe, expect, it } from 'vitest';
import { buildFactoryTrendSeries } from '../factoryTrendSeries';

const day = (date: string, out: number | null, rate: number | null, cost: number | null) => ({
  p: { date, output: out, value: out },
  q: { date, passRate: rate, value: rate },
  c: { date, totalCost: cost, value: cost },
});

function bundle(rows: Array<ReturnType<typeof day>>) {
  return {
    productionTrend: rows.map(r => r.p),
    qualityTrend: rows.map(r => r.q),
    costTrend: rows.map(r => r.c),
  };
}

describe('buildFactoryTrendSeries (B488 缺期断线，真实零值保留)', () => {
  const rows = [
    day('2026-10-27', 100, 100, null),
    day('2026-10-28', 13906.24, 97, null),
    day('2026-10-30', 80, 94.42, null),
    day('2026-10-31', 90, 99.55, null),
    day('2026-11-01', null, null, null),
  ];
  const s = buildFactoryTrendSeries(bundle(rows));

  it('横轴只到最后一个有记录的日子, 不把 11-01 之后画成 0', () => {
    expect(s.dates[0]).toBe('2026-10-27');
    expect(s.dates.at(-1)).toBe('2026-10-31');
    expect(s.dates).not.toContain('2026-11-01');
  });

  it('中间没有记录的日子是 null (断开), 不是 0', () => {
    const i = s.dates.indexOf('2026-10-29');
    expect(i).toBe(2);
    expect(s.production[i]).toBeNull();
    expect(s.quality[i]).toBeNull();
    expect(s.production).not.toContain(0);
    expect(s.quality).not.toContain(0);
  });

  it('阴性对照: 有记录的日子照常有读数, 合格率换算成百分数', () => {
    expect(s.production[s.dates.indexOf('2026-10-28')]).toBe(13906.24);
    expect(s.quality[s.dates.indexOf('2026-10-28')]).toBe(97);
    // 回归: 后端 passRate 已是百分数, 不能再乘 100 (原来 94.42 变 9442, 最高 9,955)
    expect(s.quality[s.dates.indexOf('2026-10-30')]).toBe(94.4);
    expect(Math.max(...s.quality.filter((v): v is number => v !== null))).toBeLessThanOrEqual(100);
    expect(s.hasProduction).toBe(true);
    expect(s.hasQuality).toBe(true);
  });

  it('一条成本都没填: hasCost 为 false (页面显示「暂无成本数据」), 不画全 0 的柱子', () => {
    expect(s.hasCost).toBe(false);
    expect(s.cost.every(v => v === null)).toBe(true);
  });

  it('全部没有记录: 空横轴、三项都为空', () => {
    const empty = buildFactoryTrendSeries(bundle([day('2026-11-01', null, null, null), day('2026-11-02', null, null, null)]));
    expect(empty.dates).toEqual([]);
    expect(empty.hasProduction || empty.hasQuality || empty.hasCost).toBe(false);
  });

  it('三项都是真零时保留该日和零值', () => {
    const zero = buildFactoryTrendSeries(bundle([day('2026-11-01', 0, 0, 0)]));
    expect(zero).toEqual({
      dates: ['2026-11-01'], production: [0], quality: [0], cost: [0],
      hasProduction: true, hasQuality: true, hasCost: true,
    });
  });

  it('显式 null 优先于通用 value，缺少专用字段才读取 value', () => {
    const series = buildFactoryTrendSeries({
      productionTrend: [{ date: '2026-11-01', output: null, value: 7 }, { date: '2026-11-02', value: 0 }],
      qualityTrend: [{ date: '2026-11-01', value: 92 }],
    });
    expect(series.production).toEqual([null, 0]);
    expect(series.quality).toEqual([92, null]);
  });
});
