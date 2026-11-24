import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { sourceWithChinese } from '@/i18n-pilot/sourceForTests';
import { useT } from '@/i18n-pilot/useT';
import { parse } from '@vue/compiler-sfc';
import { parse as parseTemplate, NodeTypes, type ElementNode, type TemplateChildNode } from '@vue/compiler-dom';

const rawSource = readFileSync(resolve(__dirname, '../list.vue'), 'utf8');
const source = sourceWithChinese(rawSource);

describe('clean settlement external WIP contract', () => {
  it('keeps the bounded variance reason code separate from its free-text explanation', () => {
    expect(source).toContain('quantityVarianceReason: completeForm.value.varianceReason,');
    expect(source).toContain("quantityVarianceNote: completeForm.value.varianceReason === '其他'");
    expect(source).not.toContain("quantityVarianceReason: completeForm.value.varianceReason === '其他'");
  });
  it('renders the actual semi-output input outside both clean and exception-only branches', () => {
    const template = parse(rawSource).descriptor.template!.content;
    const matches: Array<{ node: ElementNode; ancestors: ElementNode[] }> = [];
    function visit(nodes: TemplateChildNode[], ancestors: ElementNode[] = []) {
      for (const node of nodes) {
        if (node.type !== NodeTypes.ELEMENT) continue;
        if (node.props.some(p => p.type === NodeTypes.ATTRIBUTE
          && p.name === 'data-testid' && p.value?.content === 'settlement-semi-output')) {
          matches.push({ node, ancestors });
        }
        visit(node.children, [...ancestors, node]);
      }
    }
    visit(parseTemplate(template).children);
    expect(matches).toHaveLength(1);
    const { node, ancestors } = matches[0]!;
    expect(ancestors.some(n => ['el-form', 'CompatForm'].includes(n.tag))).toBe(true);
    expect([...ancestors, node].flatMap(n => n.props).some(p =>
      p.type === NodeTypes.DIRECTIVE && ['if', 'else', 'else-if'].includes(p.name)
        && (p.name === 'else' || (p.exp?.type === NodeTypes.SIMPLE_EXPRESSION
          && p.exp.content.includes('settlementPrefillClean'))))).toBe(false);
    expect(node.loc.source).toContain('v-model="completeForm.semiFinishedOutputQuantity"');
  });
  it('keeps clean settlement on confirm=true when no manual WIP exists', () => {
    expect(source).toContain('settlementPrefillClean.value && !hasManualWip');
    expect(source).toContain('confirm: true');
  });

  it('switches to the manual payload when a WIP row is added', () => {
    expect(source).toContain('const hasManualWip = settlementPrefillClean.value');
    expect(source).toContain('completeForm.value.semiFinishedConsumptions.length > 0');
    expect(source).toContain('manualOverride: true');
    expect(source).not.toContain('confirm: false');
    expect(source).toContain('rawMaterialConsumptions: buildRawConsumptionPayload()');
    expect(source).toContain('laborSegments: completeForm.value.laborSegments.length > 0');
    expect(source).toContain('semiFinishedConsumptions: buildWipConsumptionPayload()');
  });

  it('sends the semi-finished quantity on the one-click path when the input has a value', () => {
    const clean = source.slice(source.indexOf('const payload = settlementPrefillClean.value && !hasManualWip'));
    const oneClick = clean.slice(0, clean.indexOf('// Exception override path'));
    expect(oneClick).toContain('actualSemiFinishedQuantity: completeSemiFinishedOutputQuantity.value');
    expect(oneClick).not.toContain('manualOverride');
  });

  it('requires a reason and production write access for a manual override', () => {
    expect(source).toContain('manualOverrideReason: settlementManualReason.value');
    expect(source).toContain("return settlementManualReason.value ? '' : '请选择人工补录原因'");
    expect(source).toContain('? !firstWipLineError.value && !settlementManualBlockedReason.value');
  });

  it('exposes a progressive WIP entry and loads current-factory inventory', () => {
    expect(source).toContain('补充外部半成品领用');
    expect(source).toContain('@click="openSettlementManualWip"');
    expect(source).toContain('listAvailableWip(factoryId.value)');
    expect(source).toContain('当前可用');
  });

  it('blocks empty, sub-minimum, and over-available WIP quantities', () => {
    const validation = source.slice(source.indexOf('function wipLineDisabledReason'), source.indexOf('const firstRawLineError'));
    const minimum = validation.match(/line\.quantity < 0\.01\) return t\('([^']+)', \{ value1: String\(index \+ 1\) \}\)/);
    expect(minimum).not.toBeNull();
    expect(useT().zh(minimum![1]!, { value1: 3 })).toBe('第 3 行半成品领用数量必须至少为 0.01');
    expect(source).toContain(':min="0.01"');
    const maximum = validation.match(/line\.quantity > available\) return t\('([^']+)'/);
    expect(maximum).not.toBeNull();
    expect(useT().zh(maximum![1]!, { value1: 3, value2: 5, value3: 'kg' })).toBe('第 3 行半成品领用超出可用量 5kg');
    expect(source).toContain('!firstWipLineError.value');
  });
});
