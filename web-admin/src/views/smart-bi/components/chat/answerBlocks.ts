import type { ChartConfig } from '@/api/smartbi';
import { localeChain } from '@/i18n/localeRegistry';

export interface FollowUp { label: string; question: string }
type Cell = string | { value: number; display: string } | null;
export interface AnswerTable {
  type: 'table';
  columns: Array<{ label: string; kind: 'text' | 'number' | 'percent'; unit?: string; displayHeading?: string }>;
  rows: Cell[][];
  rowCount: number;
  chartRowIndices?: number[];
  previewRows: number;
  initialView: 'table' | 'chart';
  tableCollapsed: boolean;
  timeSeries?: boolean;
  truncated?: boolean;
}
type Block = AnswerTable
  | { type: 'metrics'; items: Array<{ label: string; display: string; context?: string }> }
  | { type: 'note'; text: string }
  | { type: 'details'; kind: 'dates'; title: string; items: Array<{ label: string; values: string[] }> }
  | { type: 'details'; kind: 'fields'; title: string; fields: string[]; followUps?: FollowUp[] }
  | { type: 'details'; kind: 'calculation'; title: string; fields: string[]; formula: string; filter: string; scope: string; dateRange?: [string, string] };

export interface AnswerBlocks {
  schema: 1;
  conclusion: { text: string; emphasis: string[] };
  items: Block[];
}

export function answerTable(blocks?: AnswerBlocks) {
  return blocks?.items.find(block => block.type === 'table');
}

export const SHORT_TIME_SERIES_LIMIT = 12;

export function isTimeSeries(chart: ChartConfig, table?: AnswerTable): boolean {
  if (table?.timeSeries !== undefined) return table.timeSeries;
  const xAxis = chart.option?.xAxis;
  const axis = Array.isArray(xAxis) ? xAxis[0] : xAxis;
  const column = table?.columns[0];
  if (record(axis) && axis.type === 'time') return true;
  const heading = column?.label ?? (record(axis) ? axis.name : undefined);
  // Older monthly results were sent as bars without the timeSeries flag.
  if (table && typeof heading === 'string' && /^(?:月|月份|month|mese)$/iu.test(heading.trim())
    && record(axis) && axis.type === 'category' && Array.isArray(axis.data) && axis.data.length > 0
    && axis.data.every(value => typeof value === 'string' && /^\d{4}-(?:0[1-9]|1[0-2])$/u.test(value))) return true;
  return chart.type === 'line' && typeof heading === 'string'
    && /^(?:日期|月份?|时间|周次|周|date|day|month|week|time|data|giorno|mese|settimana)$/iu.test(heading.trim());
}

export function tableChartView(table: AnswerTable, chart?: ChartConfig): 'both' | 'chart' | 'table' {
  if (!chart || table.rowCount === 1) return 'table';
  if (isTimeSeries(chart, table)) {
    return table.rowCount <= SHORT_TIME_SERIES_LIMIT ? 'both' : 'chart';
  }
  const shareColumn = table.columns.findIndex(column => column.kind === 'percent');
  if (shareColumn >= 0 && table.rows.slice(0, table.previewRows).some(row => {
    const cell = row[shareColumn];
    return cell && typeof cell === 'object' && Number.isFinite(cell.value);
  })) return 'both';
  return table.initialView;
}

const record = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value);
const text = (value: unknown): value is string => typeof value === 'string';
const texts = (value: unknown): value is string[] => Array.isArray(value) && value.every(text);
const optionalText = (value: unknown) => value === undefined || text(value);
const isCell = (cell: unknown) => cell === null || text(cell)
  || (record(cell) && typeof cell.value === 'number' && Number.isFinite(cell.value) && text(cell.display));

function isTable(block: Record<string, unknown>): boolean {
  const { columns, rows, rowCount, chartRowIndices, previewRows, initialView, tableCollapsed, timeSeries, truncated } = block;
  if (!Array.isArray(columns) || !columns.length || !Array.isArray(rows)
    || typeof rowCount !== 'number' || !Number.isSafeInteger(rowCount) || rowCount < 1) return false;
  return rows.length === Math.min(rowCount, 500)
    && (chartRowIndices === undefined || (Array.isArray(chartRowIndices) && chartRowIndices.length === rows.length
      && new Set(chartRowIndices).size === rows.length
      && chartRowIndices.every(index => Number.isSafeInteger(index) && index >= 0 && index < rowCount)))
    && previewRows === (rowCount > 20 ? 10 : rowCount)
    && (rowCount > 500 ? truncated === true : truncated === undefined || truncated === false)
    && (initialView === 'chart' || initialView === 'table') && typeof tableCollapsed === 'boolean'
    && (timeSeries === undefined || typeof timeSeries === 'boolean')
    && columns.every(column => record(column) && text(column.label) && optionalText(column.unit)
      && optionalText(column.displayHeading)
      && (column.kind === 'text' || column.kind === 'number' || column.kind === 'percent'))
    && rows.every(row => Array.isArray(row) && row.length === columns.length && row.every(isCell));
}

function isBlock(value: unknown): value is Block {
  if (!record(value)) return false;
  switch (value.type) {
    case 'table': return isTable(value);
    case 'note': return text(value.text);
    case 'metrics': return Array.isArray(value.items) && value.items.length > 0 && value.items.length <= 4
      && value.items.every(item => record(item) && text(item.label) && text(item.display) && optionalText(item.context));
    case 'details': {
      if (!text(value.title)) return false;
      switch (value.kind) {
        case 'dates': return Array.isArray(value.items)
          && value.items.every(item => record(item) && text(item.label) && texts(item.values));
        case 'fields': return texts(value.fields) && (value.followUps === undefined
          || (Array.isArray(value.followUps) && value.followUps.length <= 2
            && value.followUps.every(item => record(item) && text(item.label) && text(item.question))));
        case 'calculation': return texts(value.fields) && text(value.formula) && text(value.filter) && text(value.scope)
          && (value.dateRange === undefined || (texts(value.dateRange) && value.dateRange.length === 2));
        default: return false;
      }
    }
    default: return false;
  }
}

export function parseAnswerBlocks(value: unknown): AnswerBlocks | undefined {
  if (!record(value) || value.schema !== 1 || !record(value.conclusion)
    || !text(value.conclusion.text) || !value.conclusion.text.trim() || !texts(value.conclusion.emphasis)
    || !Array.isArray(value.items) || !value.items.length || !value.items.every(isBlock)) return undefined;
  return { schema: 1, conclusion: { text: value.conclusion.text, emphasis: value.conclusion.emphasis }, items: [...value.items] };
}

export function chartForAnswerTable(chart: ChartConfig | undefined, table: AnswerTable): ChartConfig | undefined {
  if (!chart) return undefined;
  const axisStyle = (axis: unknown) => record(axis)
    ? { ...axis, axisLabel: { ...(record(axis.axisLabel) ? axis.axisLabel : {}), fontSize: 13 } }
    : axis;
  const { xAxis, yAxis } = chart.option;
  const option = { ...chart.option, xAxis: axisStyle(xAxis), yAxis: axisStyle(yAxis) };
  const fallback = table.truncated ? undefined : { ...chart, option };
  const indices = table.chartRowIndices;
  const axis = option.xAxis;
  const series = chart.option.series;
  if (!indices || !record(axis) || axis.type !== 'category' || !Array.isArray(axis.data) || axis.data.length !== table.rowCount
    || !Array.isArray(series) || !series.length) return fallback;
  const shown = series.flatMap(item => {
    if (!record(item) || !Array.isArray(item.data) || item.data.length !== table.rowCount) return [];
    const points = item.data;
    return [{ ...item, data: indices.map(index => points[index]) }];
  });
  if (shown.length !== series.length) return fallback;
  const labels = axis.data;
  return { ...chart, option: { ...option, xAxis: { ...axis, data: indices.map(index => labels[index]) }, series: shown } };
}

export function emphasisParts(conclusion: AnswerBlocks['conclusion']) {
  const { text: content, emphasis } = conclusion;
  const patterns = [...new Set(emphasis.filter(Boolean))].sort((a, b) => b.length - a.length)
    .map(part => part.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  if (!patterns.length) return [{ text: content, strong: false }];
  return content.split(new RegExp(`(${patterns.join('|')})`, 'g'))
    .map((part, index) => ({ text: part, strong: index % 2 === 1 }));
}

export function columnHeading(column: AnswerTable['columns'][number]): string {
  return column.displayHeading ?? (column.unit ? `${column.label} (${column.unit})` : column.label);
}

const displayFormats = new Map<string, {
  formatter: Intl.NumberFormat;
  group: string;
  decimal: string;
  digits: string[];
}>();

function displayFormat(locale: string) {
  const cached = displayFormats.get(locale);
  if (cached) return cached;
  const formatter = new Intl.NumberFormat(localeChain(locale).map(entry => entry.intl), { useGrouping: true });
  const parts = formatter.formatToParts(1234567.5);
  const format = {
    formatter,
    group: parts.find(part => part.type === 'group')?.value ?? '',
    decimal: parts.find(part => part.type === 'decimal')?.value ?? '.',
    digits: Array.from({ length: 10 }, (_, digit) => formatter.format(digit)),
  };
  displayFormats.set(locale, format);
  return format;
}

/** Localize the decimal text without converting it to a float or changing the unit. */
export function localizeNumberDisplay(display: string, locale: string): string {
  const match = /^([+−-]?)(\d+(?:[.,]\d+)*)/.exec(display);
  if (!match) return display;
  const { formatter, group, decimal, digits } = displayFormat(locale);
  const sign = match[1]!;
  const number = match[2]!;
  const lastSeparator = Math.max(number.lastIndexOf('.'), number.lastIndexOf(','));
  const groups = number.split(/[.,]/);
  const first = groups[0]!;
  const groupsOnly = lastSeparator >= 0 && first.length <= 3
    && groups.slice(1).every(digits => digits.length === 3)
    && (number[first.length] === group || groups.length > 2)
    && !(number.includes('.') && number.includes(','));
  const fraction = lastSeparator >= 0 && !groupsOnly ? number.slice(lastSeparator + 1) : '';
  const integer = (fraction ? number.slice(0, lastSeparator) : number).replace(/[.,]/g, '');
  return sign + formatter.format(BigInt(integer))
    + (fraction ? decimal + fraction.replace(/\d/g, digit => digits[Number(digit)]!) : '')
    + display.slice(match[0].length);
}

export function cellDisplay(cell: Cell, column: AnswerTable['columns'][number], locale: string): string {
  if (cell === null) return '';
  const display = typeof cell === 'string' ? cell : cell.display;
  if (column.kind === 'text') return display;
  const localized = localizeNumberDisplay(display, locale);
  return column.kind === 'percent' && /\d$/.test(display) ? `${localized}%` : localized;
}

export function excelTableRows(table: AnswerTable, notice: string) {
  return [
    table.columns.map(columnHeading),
    ...table.rows.map(row => row.map(cell => cell && typeof cell === 'object' ? cell.value : cell)),
    ...(table.truncated ? [[], [notice]] : []),
  ];
}

export async function copyAnswerTable(table: AnswerTable, notice: string, locale: string) {
  const rows = [table.columns.map(columnHeading), ...table.rows.map(row =>
    row.map((cell, index) => cellDisplay(cell, table.columns[index]!, locale)))];
  const clipboardTable = document.createElement('table');
  rows.forEach((row, index) => {
    const tr = clipboardTable.insertRow();
    row.forEach(value => {
      const cell = document.createElement(index === 0 ? 'th' : 'td');
      cell.textContent = value;
      tr.append(cell);
    });
  });
  const caption = table.truncated ? clipboardTable.createCaption() : null;
  if (caption) caption.textContent = notice;
  const plain = rows.map(row => row.join('\t')).join('\n') + (caption ? `\n${notice}` : '');
  if (typeof ClipboardItem === 'undefined' || !navigator.clipboard.write) {
    await navigator.clipboard.writeText(plain);
    return;
  }
  await navigator.clipboard.write([new ClipboardItem({
    'text/html': new Blob([clipboardTable.outerHTML], { type: 'text/html' }),
    'text/plain': new Blob([plain], { type: 'text/plain' }),
  })]);
}
