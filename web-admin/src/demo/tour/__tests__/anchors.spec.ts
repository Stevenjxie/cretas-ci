import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import ts from 'typescript';
import { parse } from '@vue/compiler-sfc';
import { describe, expect, it } from 'vitest';
import router from '@/router';
import zh from '@/locales/zh-CN/common.json';
import en from '@/locales/en-US/common.json';
import itLocale from '@/locales/it-IT/common.json';
import { customerTour } from '../customer';
import type { TourStep } from '../model';

const src = resolve('src');
const modules = resolve(src, 'router/modules');
const routeSources = [resolve(src, 'router/index.ts'), ...readdirSync(modules).filter(file => file.endsWith('.ts')).map(file => resolve(modules, file))];
const read = (file: string) => readFileSync(file, 'utf-8');
const roots = new Map<string, string[]>();

function collect(node: ts.Node, visit: (node: ts.Node) => void): void {
  visit(node);
  node.forEachChild(child => collect(child, visit));
}

function parseTs(text: string): ts.SourceFile {
  return ts.createSourceFile('tour-scan.ts', text, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);
}

function vueImports(node: ts.Node, source: string): string[] {
  const paths: string[] = [];
  collect(node, child => {
    if (!ts.isStringLiteral(child) || !child.text.endsWith('.vue')) return;
    const parent = child.parent;
    const isImport = ts.isImportDeclaration(parent) ||
      (ts.isCallExpression(parent) && parent.expression.kind === ts.SyntaxKind.ImportKeyword);
    if (!isImport) return;
    paths.push(child.text.startsWith('@/') ? resolve(src, child.text.slice(2)) : resolve(dirname(source), child.text));
  });
  return paths;
}

for (const file of routeSources) {
  collect(parseTs(read(file)), node => {
    if (!ts.isObjectLiteralExpression(node)) return;
    const properties = node.properties.filter(ts.isPropertyAssignment);
    const name = properties.find(p => p.name.getText() === 'name')?.initializer;
    const component = properties.find(p => p.name.getText() === 'component')?.initializer;
    if (!name || !ts.isStringLiteral(name) || !component) return;
    const pages = vueImports(component, file);
    if (ts.isCallExpression(component) && component.expression.getText() === 'fixedBiRoute') {
      pages.push(...vueImports(parseTs(read(resolve(src, 'router/fixedBiRoute.ts'))), resolve(src, 'router/fixedBiRoute.ts')));
    }
    roots.set(name.text, pages);
  });
}

const cache = new Map<string, { anchors: string[]; children: string[] }>();
function inspect(file: string) {
  const cached = cache.get(file);
  if (cached) return cached;
  const { descriptor } = parse(read(file), { filename: file });
  const anchors: string[] = [];
  // Only static attributes on parsed template elements count; comments and bindings do not.
  function walk(node: unknown): void {
    if (!node || typeof node !== 'object') return;
    const element = node as { type?: number; props?: {
      type: number; name: string; value?: { content: string }; arg?: { content: string }; exp?: { content: string };
    }[]; children?: unknown[] };
    if (element.type === 1) {
      for (const prop of element.props ?? []) {
        if (prop.type === 6 && prop.name === 'data-tour' && prop.value) anchors.push(prop.value.content);
        // CompatSelect forwards the search-input object to the teleported input.
        if (prop.name === 'bind' && prop.arg?.content === 'search-input-attrs' && prop.exp) {
          collect(parseTs(`const attrs = ${prop.exp.content}`), child => {
            if (ts.isPropertyAssignment(child) && ts.isStringLiteral(child.name) && child.name.text === 'data-tour'
              && ts.isStringLiteral(child.initializer)) anchors.push(child.initializer.text);
          });
        }
      }
    }
    element.children?.forEach(walk);
  }
  walk(descriptor.template?.ast);
  const script = [descriptor.script?.content, descriptor.scriptSetup?.content].filter(Boolean).join('\n');
  const info = { anchors, children: vueImports(parseTs(script), file).filter(existsSync) };
  cache.set(file, info);
  return info;
}

function routeOwnsAnchor(files: readonly string[], anchor: string): boolean {
  const queue = [...files];
  const seen = new Set<string>();
  for (const file of queue) {
    if (seen.has(file)) continue;
    seen.add(file);
    const { anchors, children } = inspect(file);
    if (anchors.includes(anchor)) return true;
    queue.push(...children);
  }
  return false;
}

describe('customer tour router and anchor contract', () => {
  it.each(customerTour)('$id · $route → $anchor', (step: TourStep) => {
    const location = router.resolve({ path: step.route.replace(/:\w+/g, 'tour-fixture'), query: step.query });
    const page = location.matched.at(-1);
    expect(page, `Step ${step.id}: missing route ${step.route}`).toBeDefined();
    expect(page?.path, `Step ${step.id}: route fell through to a redirect or catch-all`).toBe(step.route);
    expect(page?.redirect, `Step ${step.id}: point directly at the current route`).toBeUndefined();
    const markers = [step.anchor, step.focus, step.highlightWith, step.dataAnchor, step.action?.type === 'type' ? step.action.from : undefined];
    for (const marker of new Set(markers)) {
      if (marker) expect(routeOwnsAnchor(roots.get(String(page?.name)) ?? [], marker),
        `Step ${step.id}: component tree for ${step.route} lost data-tour="${marker}"`).toBe(true);
    }
    for (const messages of [zh, en, itLocale]) {
      expect(messages[step.title], `Step ${step.id}: missing translated title`).toBeTruthy();
      expect(messages[step.bubble], `Step ${step.id}: missing translated bubble`).toBeTruthy();
    }
    expect([...zh[step.bubble]].length).toBeLessThanOrEqual(40);
  });

  it('rejects an anchor on an unrelated route even though it exists elsewhere', () => {
    expect(routeOwnsAnchor(roots.get('CrewHome') ?? [], 'trace.query')).toBe(false);
  });

  it.each([
    ['smart-bi/Dashboard.vue', 'dashboard.chart'],
    ['smart-bi/BlacklakeFixedChart.vue', 'dashboard.chart'],
    ['demo-tour/TourChartPoint.vue', 'dashboard.chart-point'],
    ['smart-bi/Dashboard.vue', 'dashboard.kpi'],
    ['smart-bi/Dashboard.vue', 'dashboard.insight'],
    ['smart-bi/BlacklakeFixedBoard.vue', 'dashboard.kpi'],
    ['smart-bi/BlacklakeFixedBoard.vue', 'dashboard.insight'],
    ['smart-bi/BlacklakeFixedBoard.vue', 'dashboard.finding'],
    ['smart-bi/BusinessAnalysisHub.vue', 'business.tabs'],
    ['smart-bi/FixedBiSourcePage.vue', 'business.tabs'],
    ['smart-bi/FixedBiSourcePage.vue', 'business.trend'],
    ['smart-bi/FixedBiSourcePage.vue', 'business.kpi'],
    ['smart-bi/AIQuery.vue', 'ask.input'],
    ['smart-bi/FactoryAnalysisChat.vue', 'ask.input'],
    ['smart-bi/FactoryAnalysisChat.vue', 'ask.question'],
    ['smart-bi/FactoryAnalysisChat.vue', 'ask.examples'],
    ['analytics/SupplyChainOverview.vue', 'supply.overview'],
    ['smart-bi/BlacklakeFixedBoard.vue', 'supply.overview'],
    ['smart-bi/BlacklakeFixedBoard.vue', 'supply.flow'],
    ['warehouse/MaterialPriceTrendView.vue', 'supply.price'],
    ['smart-bi/BlacklakeFixedBoard.vue', 'supply.price'],
    ['smart-bi/BlacklakeFixedBoard.vue', 'supply.price-filter'],
  ])('keeps alternate source %s anchored at %s', (page, anchor) => {
    expect(inspect(resolve(src, 'views', page)).anchors, `Source variant ${page} lost data-tour="${anchor}"`).toContain(anchor);
  });
});
