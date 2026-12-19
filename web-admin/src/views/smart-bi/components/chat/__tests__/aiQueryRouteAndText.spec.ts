import { describe, it, expect } from 'vitest';
import { chooseAiQueryRoute } from '../aiQueryRoute';
import { sanitizeFactoryAiText } from '../factoryAiText';

describe('chooseAiQueryRoute (问题 51)', () => {
  it('咨询页 + 已选数据源 → 上传数据问答', () => {
    expect(chooseAiQueryRoute({ tab: 'consult', hasAnyWrite: true, sourceBound: true })).toBe('upload-analysis');
    expect(chooseAiQueryRoute({ tab: 'consult', hasAnyWrite: false, sourceBound: true })).toBe('upload-analysis');
  });
  it('没有数据源 → Java 意图层 (阴性对照)', () => {
    expect(chooseAiQueryRoute({ tab: 'consult', hasAnyWrite: true, sourceBound: false })).toBe('java-intent');
  });
  it('操作页 (有写权限) → Java 意图层, 写操作确认链不变', () => {
    expect(chooseAiQueryRoute({ tab: 'operate', hasAnyWrite: true, sourceBound: true })).toBe('java-intent');
  });
  it('只读账号即使 tab 是 operate 也按咨询处理', () => {
    expect(chooseAiQueryRoute({ tab: 'operate', hasAnyWrite: false, sourceBound: true })).toBe('upload-analysis');
  });
});

describe('sanitizeFactoryAiText (对话标准 V3)', () => {
  it('B042 成品和四个原料批号在回答与再次渲染时都完整保留', () => {
    const answer = [
      '批次 DEMO-20261105-PB-024 用了 4 个原料批次：',
      ...[2, 3, 4, 7].map(n => `• 原料（批次 DEMO-20261105-MB-024-${n}）`),
      '该批次出货 1 笔。',
    ].join('\n');
    const displayed = sanitizeFactoryAiText(answer);
    expect(displayed).toBe(answer.replace('：\n', '\n'));
    expect(sanitizeFactoryAiText(displayed)).toBe(displayed);
  });
  it('保留含数字的分段编号，仍移除独立状态码和内部字段', () => {
    expect(sanitizeFactoryAiText('批次 QA-SWEEP1210-NO-RECALL-76219 FAILED TRACE_BATCH'))
      .toBe('批次 QA-SWEEP1210-NO-RECALL-76219');
    expect(sanitizeFactoryAiText('状态 DEMO 已结束')).toBe('状态 已结束');
  });
  it('仅末尾附数字的状态码仍清洗英文，保留数字和同句批号', () => {
    expect(sanitizeFactoryAiText('状态 FAILED-500')).toBe('状态 -500');
    expect(sanitizeFactoryAiText('批次 DEMO-20261105-PB-024 状态 SERVER-ERROR-503'))
      .toBe('批次 DEMO-20261105-PB-024 状态 --503');
  });
  it.each([
    ['503-SERVICE-UNAVAILABLE', '503--'],
    ['503-SERVICE-UNAVAILABLE-01', '503---01'],
    ['HTTP-503-SERVICE-UNAVAILABLE', '-503--'],
    ['500-SERVER-502-ERROR-01', '500--502--01'],
  ])('清洗含纯数字段的状态码 %s，保留批号、数字和标点', (code, cleaned) => {
    const batch = '批次 QA-SWEEP1210-NO-RECALL-76219，状态：';
    const result = sanitizeFactoryAiText(batch + code);
    expect(result).toBe(batch + cleaned);
    expect(sanitizeFactoryAiText(result)).toBe(result);
  });
  it.each([
    ['HTTP503-SERVICE-UNAVAILABLE', 'HTTP503--'],
    ['SERVER-HTTP503-ERROR-01', '-HTTP503--01'],
    ['SERVICE-UNAVAILABLE-503HTTP', '--503HTTP'],
  ])('混合字母数字段不能豁免整个状态码 %s', (code, cleaned) => {
    const result = sanitizeFactoryAiText('状态 ' + code);
    expect(result).toBe('状态 ' + cleaned);
    expect(sanitizeFactoryAiText(result)).toBe(result);
  });
  it('双连字符后的数字不能让前面的英文状态码保留下来', () => {
    expect(sanitizeFactoryAiText('状态 FAILED-ERROR--1')).toBe('状态 ---1');
  });
  it('E21 原文: indicator_code、indicator_codes 不露英文', () => {
    const out = sanitizeFactoryAiText('还需要以下信息：indicator_code、indicator_codes');
    expect(out).toBe('还需要以下信息：指标');
    expect(out).not.toMatch(/[A-Za-z]_[A-Za-z]/);
  });
  it('未知英文标识整段去掉, 标点收拾干净', () => {
    expect(sanitizeFactoryAiText('缺少参数：foo_bar_id，请补充。')).toBe('缺少参数：请补充。');
    expect(sanitizeFactoryAiText('状态 IN_PROGRESS 已更新')).not.toContain('IN_PROGRESS');
  });
  it('中文、数字、金额、普通英文词原样 (阴性对照)', () => {
    const s = '10月华北演示客户买得最多，¥16,927.44，占 34.8%；Top 3 SKU 见图。';
    expect(sanitizeFactoryAiText(s)).toBe(s);
  });
});
