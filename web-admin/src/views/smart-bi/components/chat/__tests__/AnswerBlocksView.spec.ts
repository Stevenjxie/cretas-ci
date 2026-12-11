import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import type { AnswerBlocks, AnswerTable } from '../answerBlocks';

vi.mock(import('@/locales/locales.json'), async importOriginal => {
  const manifest = (await importOriginal()).default;
  return { default: { ...manifest, locales: [...manifest.locales, {
    code: 'qa-IN', name: 'QA', fallback: manifest.defaultLocale, intl: 'en-IN',
    element: 'en', nuxt: 'en', status: 'enabled', modelName: 'QA',
  }] } };
});

// vitest setup 已预加载过 i18n（带真实 locales.json）；本用例 mock 了语言清单，必须拿全新的模块实例
vi.resetModules();
const { i18n, preloadAllLocales } = await import('@/i18n');
const { setExplicitLocale } = await import('@/i18n/preferences');
const { default: AnswerBlocksView } = await import('../AnswerBlocksView.vue');
const { chartForAnswerTable, excelTableRows, parseAnswerBlocks, tableChartView } = await import('../answerBlocks');
await preloadAllLocales();

const button = { inheritAttrs: true, template: '<button type="button"><slot /></button>' };
const cases = [
  ['zh-CN', '最高', '看全部日期', '系统按数据计算，看怎么算的', '可用字段', '图', '表', '复制', '导出 Excel', '计算范围'],
  ['en-US', 'Highest', 'See all dates', 'Calculated from the data. See how', 'Available fields', 'Chart', 'Table', 'Copy', 'Export Excel', 'Calculation scope'],
  ['it-IT', 'Massimo', 'Vedi tutte le date', 'Calcolato dai dati. Vedi il calcolo', 'Campi disponibili', 'Grafico', 'Tabella', 'Copia', 'Esporta Excel', 'Ambito del calcolo'],
] as const;

function table(rowCount = 21): AnswerTable {
  return {
    type: 'table', columns: [{ label: 'Product', kind: 'text' }, { label: 'Weight', kind: 'number', unit: 'kg' }],
    rows: Array.from({ length: Math.min(rowCount, 500) }, (_, i) => [`P${i + 1}`, { value: i + 1, display: String(i + 1) }]),
    rowCount, previewRows: rowCount > 20 ? 10 : rowCount,
    initialView: 'chart', tableCollapsed: rowCount > 31, ...(rowCount > 500 ? { truncated: true } : {}),
  };
}

function payload(items: AnswerBlocks['items']): AnswerBlocks {
  return { schema: 1, conclusion: { text: 'P1 · 1 kg', emphasis: ['1 kg'] }, items };
}

function show(blocks: AnswerBlocks, hasChart = false, busy = false) {
  return mount(AnswerBlocksView, {
    props: { blocks, chartViews: blocks.items.map(block => hasChart && block.type === 'table' ? block.initialView : undefined), busy },
    slots: { chart: '<figure data-chart>1 kg</figure>' },
    global: { stubs: { UButton: button } },
  });
}

it('renders the grouped chart and the legal numeric share bar together', () => {
  const source = table(2);
  source.columns.push({ label: 'Share', kind: 'percent' });
  source.rows[0]!.push({ value: 38, display: '38%' });
  source.rows[1]!.push('62%');
  const chart = { type: 'bar' as const, title: 'Production share', option: {} };
  const wrapper = mount(AnswerBlocksView, {
    props: { blocks: payload([source]), chartViews: [tableChartView(source, chart)], busy: false },
    slots: { chart: '<figure data-chart>Production share</figure>' },
    global: { stubs: { UButton: button } },
  });
  try {
    expect(wrapper.get('[data-chart]').text()).toBe('Production share');
    expect(wrapper.findAll('.result-table .share-track > span').map(bar => bar.attributes('style'))).toEqual(['width: 38%;']);
    source.rows[0]![2] = '38%';
    expect(tableChartView(source, chart)).toBe('chart');
  } finally {
    wrapper.unmount();
  }
});

afterEach(() => {
  setExplicitLocale('zh-CN');
  vi.unstubAllGlobals();
});

describe('schema 1 answers', () => {
  it.each(cases)('renders each block and localized actions in %s', async (locale, label, dates, calculation, fields, chart, tab, copy, exportLabel, scope) => {
    setExplicitLocale(locale);
    const wrapper = show(payload([
      { type: 'metrics', items: [{ label, display: '1 kg', context: '2026-01-01' }] },
      table(3),
      { type: 'details', kind: 'dates', title: dates, items: [{ label, values: ['2026-01-01', '2026-01-02'] }] },
      { type: 'note', text: '2026-01-01 – 2026-01-02' },
      { type: 'details', kind: 'calculation', title: calculation, fields: ['Weight'], formula: 'Σ', filter: '2026', scope: '3', dateRange: ['2026-01-01', '2026-01-02'] },
      { type: 'details', kind: 'fields', title: fields, fields: ['Weight'], followUps: [{ label: 'Σ', question: 'Weight?' }] },
    ]), true);
    expect(wrapper.get('.conclusion strong').text()).toBe('1 kg');
    expect(wrapper.get('[data-testid="answer-metrics"]').text()).toContain(label);
    expect(wrapper.get('[data-kind="dates"] summary').text()).toBe(dates);
    expect(wrapper.get('.answer-blocks > p.subtle').text()).toBe('2026-01-01 – 2026-01-02');
    expect(wrapper.get('[data-kind="calculation"] summary').text()).toBe(calculation);
    expect(wrapper.get('[data-kind="calculation"] dl').text()).toContain(scope);
    expect(wrapper.get('.fields p').text()).toContain(fields);
    expect(wrapper.findAll('button').map(control => control.text())).toEqual([chart, tab, copy, exportLabel, 'Σ']);
    await wrapper.get('.follow-ups button').trigger('click');
    expect(wrapper.emitted('followUp')).toEqual([[{ label: 'Σ', question: 'Weight?' }]]);
    wrapper.unmount();
  });

  it('rejects absent, unknown and malformed blocks for Markdown fallback', () => {
    expect(parseAnswerBlocks(undefined)).toBeUndefined();
    expect(parseAnswerBlocks({ ...payload([table(2)]), schema: 2 })).toBeUndefined();
    expect(parseAnswerBlocks(payload([]))).toBeUndefined();
    expect(parseAnswerBlocks(payload([{ ...table(), rows: table().rows.slice(0, 10) }]))).toBeUndefined();
    expect(parseAnswerBlocks(payload([{ ...table(2), rows: [['one'], ['two']] }]))).toBeUndefined();
    expect(parseAnswerBlocks({ schema: 1, conclusion: { text: 'Result', emphasis: [] },
      items: [{ ...table(2), timeSeries: 'true' }] })).toBeUndefined();
    expect(parseAnswerBlocks(payload([table()]))?.items[0]).toEqual(table());
  });

  it('accepts a one-row force_table result and emits the complete table for export', async () => {
    const source = { ...table(1), chartRowIndices: [0] };
    const parsed = parseAnswerBlocks(payload([source]));
    expect(parsed?.items[0]).toEqual(source);
    const wrapper = show(parsed!);
    expect(wrapper.findAll('tbody tr')).toHaveLength(1);
    await wrapper.findAll('.data-actions button')[1]!.trigger('click');
    expect(wrapper.emitted('export')?.[0]?.[0]).toEqual(source);
    expect(excelTableRows(source, '')).toEqual([['Product', 'Weight (kg)'], ['P1', 1]]);
    wrapper.unmount();
  });

  it('leaves a redacted cell empty and exports only the received fields', () => {
    const safe = table(2);
    safe.rows[1]![1] = null;
    const wrapper = show(parseAnswerBlocks(payload([safe]))!);
    expect(wrapper.findAll('tbody tr')[1]?.findAll('td').map(cell => cell.text())).toEqual(['P2', '']);
    expect(wrapper.text()).not.toMatch(/cost|price|成本|毛利/i);
    expect(excelTableRows(safe, '')).toEqual([['Product', 'Weight (kg)'], ['P1', 1], ['P2', null]]);
    expect(wrapper.find('.view-switch').exists()).toBe(false);
    expect(wrapper.find('.share-track').exists()).toBe(false);
    expect(wrapper.find('.follow-ups').exists()).toBe(false);
    wrapper.unmount();
  });

  it('uses only numeric percent cells supplied in blocks for the share bars', () => {
    const source = table(3);
    source.columns.push({ label: 'Share', kind: 'percent' });
    source.rows[0]!.push({ value: 38, display: '38.00' });
    source.rows[1]!.push(null);
    source.rows[2]!.push('28.67%');
    const wrapper = show(payload([source]));
    expect(wrapper.findAll('.result-table .share-track > span').map(bar => (bar.element as HTMLElement).style.width)).toEqual(['38%']);
    expect(wrapper.findAll('tbody tr').map(row => row.findAll('td').at(-1)?.text())).toEqual(['38.00%', '', '28.67%']);
    wrapper.unmount();
  });

  it('preserves numeric share bars in narrow-screen records for wide result tables', () => {
    const source = table(3);
    source.columns.push({ label: 'Orders', kind: 'number' }, { label: 'Period', kind: 'text' }, { label: 'Share', kind: 'percent' });
    source.rows[0]!.push('1', 'November', { value: 38, display: '38.00' });
    source.rows[1]!.push('1', 'November', null);
    source.rows[2]!.push('1', 'November', '28.67%');
    const wrapper = show(payload([source]));

    expect(wrapper.get('.responsive-results').classes()).toContain('wide-mobile');
    expect(wrapper.findAll('.record-list .share-track > span').map(bar => (bar.element as HTMLElement).style.width)).toEqual(['38%']);
    expect(wrapper.findAll('.record').map(row => row.findAll('dd').at(-1)?.text())).toEqual(['38.00%', '', '28.67%']);
    wrapper.unmount();
  });

  it('switches chart and table, expands a historical turn, and exports beyond the preview', async () => {
    const source = table();
    const wrapper = show(payload([source]), true);
    expect(wrapper.get('[data-chart]').exists()).toBe(true);
    await wrapper.findAll('.view-switch button')[1]!.trigger('click');
    expect(wrapper.emitted('view')).toEqual([[0, false]]);
    expect(wrapper.findAll('tbody tr')).toHaveLength(10);
    await wrapper.get('button[aria-expanded]').trigger('click');
    expect(wrapper.findAll('tbody tr')).toHaveLength(21);
    await wrapper.findAll('.view-switch button')[0]!.trigger('click');
    await wrapper.findAll('.view-switch button')[1]!.trigger('click');
    expect(wrapper.findAll('tbody tr')).toHaveLength(21);
    await wrapper.findAll('.data-actions button')[1]!.trigger('click');
    expect(wrapper.emitted('export')?.[0]?.[0]).toEqual(source);
    expect(excelTableRows(source, '')[21]).toEqual(['P21', 21]);
    wrapper.unmount();
  });

  it('copies ordinary and HTML table formats for all rows and labels a capped export', async () => {
    const source = table(501);
    source.rows[500 - 1]![0] = '<img src=x onerror=alert(1)>';
    class Item { constructor(public formats: Record<string, Blob>) {} }
    const write = vi.fn().mockResolvedValue(undefined);
    vi.stubGlobal('ClipboardItem', Item);
    vi.stubGlobal('navigator', { clipboard: { write } });
    const wrapper = show(payload([source]));
    expect(wrapper.get('.table-block > p.subtle').text()).toBe('只含前 500 行');
    await wrapper.findAll('.data-actions button')[0]!.trigger('click');
    await flushPromises();
    const formats = (write.mock.calls[0]?.[0][0] as Item).formats;
    const read = (blob: Blob) => new Promise<string>((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result));
      reader.onerror = reject;
      reader.readAsText(blob);
    });
    expect(await read(formats['text/html']!)).toContain('<td>&lt;img src=x onerror=alert(1)&gt;</td>');
    expect(await read(formats['text/plain']!)).toContain('<img src=x onerror=alert(1)>\t500\n只含前 500 行');
    expect(excelTableRows(source, '只含前 500 行').at(-1)).toEqual(['只含前 500 行']);
    await wrapper.setProps({ busy: true });
    expect(wrapper.findAll('.data-actions button').every(control => control.attributes('disabled') !== undefined)).toBe(true);
    wrapper.unmount();
  });

  it('caps the chart to the same authorized rows without recalculating any points', () => {
    const source = table(501);
    const data = Array.from({ length: 501 }, (_, index) => (index + 1) * 0.375);
    source.chartRowIndices = Array.from({ length: 500 }, (_, index) => 500 - index);
    const chart = { type: 'line' as const, title: 'Quantity', option: {
      xAxis: { type: 'category', data: data.map((_point, index) => `P${index + 1}`).reverse() },
      series: [{ type: 'line', data: [...data].reverse() }],
    } };
    const option = chartForAnswerTable(chart, source)?.option;
    expect(option?.xAxis).toEqual({ type: 'category', axisLabel: { fontSize: 13 }, data: source.rows.map(row => row[0]) });
    expect(option?.series).toEqual([{ type: 'line', data: data.slice(0, 500) }]);
    expect(chart.option.series[0]!.data).toHaveLength(501);
    expect(chartForAnswerTable(chart, table(502))).toBeUndefined();
    expect(parseAnswerBlocks(payload([{ ...source, chartRowIndices: Array(500).fill(1) }]))).toBeUndefined();

    const duplicate = table(2);
    duplicate.rows = [['A B', { value: 8, display: '8' }], ['A B', { value: 3, display: '3' }]];
    duplicate.chartRowIndices = [1, 0];
    const duplicateChart = { ...chart, option: {
      xAxis: { type: 'category', data: ['A\nB', 'A B'] }, series: [{ type: 'line', data: [3, 8] }],
    } };
    expect(chartForAnswerTable(duplicateChart, duplicate)?.option.series).toEqual([{ type: 'line', data: [8, 3] }]);
  });

  it.each([
    ['zh-CN', '13543.20', '13,543.20'],
    ['en-US', '13543.20', '13,543.20'],
    ['it-IT', '13543.20', '13.543,20'],
  ] as const)('groups table, metric and clipboard values in %s while Excel stays numeric', async (locale, raw, formatted) => {
    setExplicitLocale(locale);
    const source = table(2);
    source.columns.push({ label: 'Rate', kind: 'percent' });
    source.rows = [['A', { value: 13543.2, display: raw }, { value: 13543.2, display: raw }],
      ['B', { value: 13543.2, display: formatted }, null]];
    const writeText = vi.fn().mockResolvedValue(undefined);
    vi.stubGlobal('ClipboardItem', undefined);
    vi.stubGlobal('navigator', { clipboard: { writeText } });
    const wrapper = show(payload([{ type: 'metrics', items: [{ label: 'Weight', display: `${raw} kg` }] }, source]));
    expect(wrapper.get('.metric-value').text()).toBe(`${formatted} kg`);
    expect(wrapper.findAll('tbody tr').map(row => row.findAll('td').map(cell => cell.text())))
      .toEqual([['A', formatted, `${formatted}%`], ['B', formatted, '']]);
    await wrapper.findAll('.data-actions button')[0]!.trigger('click');
    expect(writeText).toHaveBeenCalledWith(expect.stringContaining(`A\t${formatted}\t${formatted}%`));
    expect(excelTableRows(source, '')[1]).toEqual(['A', 13543.2, 13543.2]);
    wrapper.unmount();
  });

  it('uses an added catalog and its registered Intl locale without component changes', async () => {
    i18n.global.setLocaleMessage('qa-IN', {
      common: { ask: { answer: { chart: 'QA chart', table: 'QA table', copy: 'QA copy' } } },
    });
    setExplicitLocale('qa-IN');
    const source = table(2);
    source.rows[0]![1] = { value: 1234567.2, display: '1,234,567.20' };
    const wrapper = show(payload([source]), true);
    try {
      expect(wrapper.get('.view-switch button').text()).toBe('QA chart');
      expect(wrapper.get('.data-actions button').text()).toBe('QA copy');
      await wrapper.findAll('.view-switch button')[1]!.trigger('click');
      expect(wrapper.get('tbody tr').findAll('td')[1]?.text()).toBe('12,34,567.20');
    } finally {
      wrapper.unmount();
    }
  });
});
