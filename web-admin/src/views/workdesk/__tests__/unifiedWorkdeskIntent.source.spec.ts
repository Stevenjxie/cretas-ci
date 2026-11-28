import { readFileSync } from 'node:fs';
import { parse } from '@vue/compiler-sfc';
import { NodeTypes, type TemplateChildNode } from '@vue/compiler-dom';
import ts from 'typescript';
import { describe, expect, it } from 'vitest';

const predicates = new Set(['includes', 'match', 'matchAll', 'test', 'exec', 'search', 'startsWith', 'endsWith']);

const sources = [
  ['../SalesOwnerWorkdesk.vue', ["employeePaths.includes('/sales/orders')", "props.employeePaths.includes('/sales/orders')"]],
  ['../WarehouseKeeperWorkdesk.vue', ["employeePaths.includes('/warehouse/materials')"]],
  ['../PurchaserWorkdesk.vue', [
    "employeePaths.includes('/procurement/orders')", "props.employeePaths.includes('/procurement/orders')", "url.startsWith('/')",
  ]],
  ['../../../composables/useWorkdeskIntent.ts', [
    "['DENIED', 'NO_PERMISSION', 'PERMISSION_DENIED'].includes(result.status || '')",
    "['FAILED', 'ERROR', 'NOT_RECOGNIZED'].includes(result.status || '')",
    String.raw`/[\u4e00-\u9fff]/.test(result.message)`,
    'notice.test(replyText)',
  ]],
] as const;

function templateExpressions(node: TemplateChildNode): string[] {
  switch (node.type) {
    case NodeTypes.ELEMENT:
      return [
        ...node.props.flatMap(prop => prop.type === NodeTypes.DIRECTIVE && prop.exp?.type === NodeTypes.SIMPLE_EXPRESSION
          ? [prop.exp.content] : []),
        ...node.children.flatMap(templateExpressions),
      ];
    case NodeTypes.INTERPOLATION:
      return node.content.type === NodeTypes.SIMPLE_EXPRESSION ? [node.content.content] : [];
    default:
      return [];
  }
}

function predicateCalls(code: string): string[] {
  const source = ts.createSourceFile('workdesk.ts', code, ts.ScriptTarget.Latest, true);
  const calls: string[] = [];
  function visit(node: ts.Node) {
    if (ts.isCallExpression(node)) {
      const access = node.expression;
      const method = ts.isPropertyAccessExpression(access) ? access.name.text
        : ts.isElementAccessExpression(access) && ts.isStringLiteralLike(access.argumentExpression)
          ? access.argumentExpression.text : '';
      if (predicates.has(method)) calls.push(node.getText(source));
    }
    ts.forEachChild(node, visit);
  }
  visit(source);
  return calls;
}

describe('workdesk source sends meaning and dates to the AI decision model', () => {
  it.each(sources)('allows only non-question predicates in %s', (path, permitted) => {
    const code = readFileSync(new URL(path, import.meta.url), 'utf8');
    const allowed = new Set<string>(permitted);
    if (!path.endsWith('.vue')) {
      expect(predicateCalls(code).filter(call => !allowed.has(call))).toEqual([]);
      return;
    }
    const { descriptor, errors } = parse(code);
    expect(errors).toEqual([]);
    const expressions = descriptor.template?.ast?.children.flatMap(templateExpressions) ?? [];
    const sections = [descriptor.script?.content ?? '', descriptor.scriptSetup?.content ?? '', ...expressions];
    const unexpected = sections.flatMap(predicateCalls).filter(call => !allowed.has(call));
    expect(unexpected).toEqual([]);
  });
});
