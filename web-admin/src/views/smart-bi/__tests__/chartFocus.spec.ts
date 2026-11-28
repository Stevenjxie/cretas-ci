import { describe, expect, it } from 'vitest';
import { drillEvidence, focusContext, verifyPoints, zoomRange } from '../chartFocus';
import { askAiSeed, synthesisItems } from '../blacklakeBoardAi';

const points = ['a', 'b', 'c', 'd', 'e'].map((label, value) => ({ label, value }));

describe('chartFocus (B529)', () => {
  it('verifyPoints: focus wins, then zoom window, else every point', () => {
    expect(verifyPoints(points, 'c', [0, 1]).map(p => p.label)).toEqual(['c']);
    expect(verifyPoints(points, null, [1, 3]).map(p => p.label)).toEqual(['b', 'c', 'd']);
    expect(verifyPoints(points, null, null)).toHaveLength(5);
    expect(verifyPoints(points, 'missing', [3, 99]).map(p => p.label)).toEqual(['d', 'e']);
  });

  it('zoomRange reads value, percent and batch forms', () => {
    expect(zoomRange({ startValue: 1, endValue: 2 }, 5)).toEqual([1, 2]);
    expect(zoomRange({ start: 0, end: 50 }, 5)).toEqual([0, 2]);
    expect(zoomRange({ batch: [{ start: 50, end: 100 }] }, 5)).toEqual([2, 4]);
    expect(zoomRange({}, 5)).toBeNull();
    expect(zoomRange({ start: 0, end: 100 }, 0)).toBeNull();
  });

  it('drillEvidence keeps the first rows only and focusContext carries the point', () => {
    const table = { columns: ['A', 'B'], rows: Array.from({ length: 10 }, (_, i) => [`x${i}`, `${i}`]) };
    expect(drillEvidence(table, 2)).toBe('A=x0，B=0；A=x1，B=1');
    expect(drillEvidence(null)).toBe('');
    const context = focusContext({ chartKey: 'k', chartTitle: 'T', unit: 'CNY', label: '2026-11-26', value: 5, evidence: 'A=1' });
    expect(context).toEqual({ key: 'focus:k:2026-11-26', title: 'T · 2026-11-26', dataSummary: '2026-11-26: 5 CNY；A=1', dataScope: '2026-11-26' });
  });

  it('askAiSeed appends the evidence and stays within the 1000-char question cap', () => {
    const t = (key: string, values?: Record<string, string | number>) => `${key}:${values?.rows ?? ''}`;
    expect(askAiSeed({ question: 'Q' }, t)).toBe('Q');
    const seeded = askAiSeed({ question: 'Q', focus: { chartKey: 'k', chartTitle: 'T', unit: '', label: 'L', value: 1, evidence: 'E'.repeat(2000) } }, t);
    expect(seeded.startsWith('Q\ncommon.blacklakeFixed.drill.evidence:EEE')).toBe(true);
    expect(seeded).toHaveLength(1000);
  });

  it('synthesisItems lists findings, then notices, then chart totals', () => {
    const items = synthesisItems(['f'], ['n'], [{ key: 'c', title: 'Cost', unit: 'CNY', kind: 'line', points: [], basis: '', total: 12, previous: null, finding: '' }]);
    expect(items[0]).toBe('f');
    expect(items[1]).toBe('n');
    expect(items[2]).toMatch(/^Cost: 12/);
  });
});
