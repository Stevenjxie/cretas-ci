import { afterEach, expect, it } from 'vitest';
import { i18n } from '@/i18n';
import { localizeAskChartTitle } from '../askChartLabels';

const initialLocale = i18n.global.locale.value;
afterEach(() => { i18n.global.locale.value = initialLocale; });

it.each([
  ['en-US', '产量 by 产品ID', '产量 trend', 'Data overview'],
  ['it-IT', '产量 per 产品ID', 'Andamento di 产量', 'Panoramica dei dati'],
])('localizes system words for %s and preserves upload field names', (locale, grouped, trend, overview) => {
  i18n.global.locale.value = locale;
  expect(localizeAskChartTitle('按「产品ID」汇总「产量」')).toBe(grouped);
  expect(localizeAskChartTitle('产量趋势分析')).toBe(trend);
  expect(localizeAskChartTitle('数据概览')).toBe(overview);
  expect(localizeAskChartTitle('产品ID')).toBe('产品ID');
  expect(localizeAskChartTitle('用户自定义图名')).toBe('用户自定义图名');
});
