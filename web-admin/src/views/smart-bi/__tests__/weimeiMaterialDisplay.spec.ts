import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { i18n } from '@/i18n';
import { displayWeimeiMaterialAnswer, displayWeimeiMaterialData } from '../../../utils/weimeiMaterialDisplay';

describe('味美 FAR02 展示', () => {
  it('按语言展示别名并保留其他工厂原值', () => {
    const previous = i18n.global.locale.value;
    try {
      for (const [locale, expected] of [['zh-CN', '面粉（FAR02）'], ['en-US', 'Flour (FAR02)'], ['it-IT', 'Farina (FAR02)']] as const) {
        i18n.global.locale.value = locale;
        expect(displayWeimeiMaterialAnswer('FAR02', 'FOOD_0000_001')).toBe(expected);
        expect(displayWeimeiMaterialAnswer('FAR02', 'LIUSHANMEN')).toBe('FAR02');
      }
    } finally { i18n.global.locale.value = previous; }
  });
  it('只替换味美已核实的物料表述', () => {
    expect(displayWeimeiMaterialAnswer('FAR01 饺子粉、FAR02 面粉', 'FOOD_0000_001'))
      .toBe('FAR01 饺子粉、面粉（FAR02）');
    expect(displayWeimeiMaterialAnswer('FAR02 面粉', 'F006')).toBe('FAR02 面粉');
    expect(displayWeimeiMaterialAnswer('FAR020 面粉、FAR02 面条', 'FOOD_0000_001'))
      .toBe('FAR020 面粉、FAR02 面条');
  });

  it('流式和普通回答均在展示时调用映射', () => {
    const source = readFileSync(resolve(__dirname, '../AIQuery.vue'), 'utf8');
    expect(source).toContain('{{ displayWeimeiMaterialAnswer(customerSafeAnswer(message.content), factoryId) }}');
    expect(source).toContain('renderAiMarkdown(displayWeimeiMaterialAnswer(customerSafeAnswer(message.content), factoryId))');
  });

  it('结构化结果、表格和图表的显示数据映射不修改原数据或追问', () => {
    const input = { conclusion: 'FAR02 面粉', rows: [['FAR02', 12], ['FAR020', 3]],
      option: { xAxis: { data: ['FAR02', 'FAR01'] } }, question: '查询 FAR02 面粉' };
    const result = displayWeimeiMaterialData(input, 'FOOD_0000_001');
    expect(result.conclusion).toBe('面粉（FAR02）');
    expect(result.rows[0]).toEqual(['面粉（FAR02）', 12]);
    expect(result.rows[1]).toEqual(['FAR020', 3]);
    expect(result.option.xAxis.data).toEqual(['面粉（FAR02）', 'FAR01']);
    expect(result.question).toBe(input.question);
    expect(input.rows[0]).toEqual(['FAR02', 12]);
    expect(displayWeimeiMaterialData(input, 'LIUSHANMEN')).toBe(input);
  });

  it('问数页面将展示映射接到结构化块、旧表格和图表', () => {
    const source = readFileSync(resolve(__dirname, '../AIQuery.vue'), 'utf8');
    expect(source).toContain(':blocks="displayWeimeiMaterialData(message.blocks, factoryId)"');
    expect(source).toContain(':data="displayWeimeiMaterialData(message.table.data, factoryId)"');
    expect(source).toContain('processEChartsOptions(displayWeimeiMaterialData(chartConfig.option, factoryId.value)');
  });
});
