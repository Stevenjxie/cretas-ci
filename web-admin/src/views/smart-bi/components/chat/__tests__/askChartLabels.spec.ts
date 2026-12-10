import { afterEach, expect, it } from 'vitest';
import { i18n } from '@/i18n';
import { localizeAskChartTitle } from '../askChartLabels';

const initialLocale = i18n.global.locale.value;
afterEach(() => { i18n.global.locale.value = initialLocale; });

it.each([
  ['en-US', '产量 by Product ID', '产量 trend', 'Data overview'],
  ['it-IT', '产量 per ID prodotto', 'Andamento di 产量', 'Panoramica dei dati'],
])('localizes generated captions for %s and preserves other field names', (locale, grouped, trend, overview) => {
  i18n.global.locale.value = locale;
  expect(localizeAskChartTitle('按「产品ID」汇总「产量」')).toBe(grouped);
  expect(localizeAskChartTitle('产量趋势分析')).toBe(trend);
  expect(localizeAskChartTitle('数据概览')).toBe(overview);
  expect(localizeAskChartTitle('产品ID')).toBe('产品ID');
  expect(localizeAskChartTitle('按「客户自定义ID」汇总「产量」')).toContain('客户自定义ID');
  expect(localizeAskChartTitle('用户自定义图名')).toBe('用户自定义图名');
});
