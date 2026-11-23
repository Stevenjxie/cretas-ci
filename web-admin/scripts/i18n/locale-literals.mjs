import { execFileSync } from 'node:child_process';
import { parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import { repo } from './catalogs.mjs';

export const sourceRoot = 'web-admin/src';
const codePattern = /(?<![\w-])[a-z]{2,3}(?:-[A-Z][a-z]{3})?-(?:[A-Z]{2}|\d{3})(?![\w-])/g;

export function scanLocaleLiterals(path, text, codes) {
  const known = new Set(codes.map(code => code.toLowerCase()));
  const hits = [];
  const collect = (value, line) => {
    for (const match of value.matchAll(/[\w]+(?:-[\w]+)+/g)) {
      if (known.has(match[0].toLowerCase())) hits.push({ code: match[0], line });
      else for (const code of match[0].match(codePattern) ?? []) hits.push({ code, line });
    }
  };
  const script = (source, offset = 0, kind = ts.ScriptKind.TSX) => {
    const ast = ts.createSourceFile(path, source, ts.ScriptTarget.Latest, true, kind);
    const visit = node => {
      if (ts.isStringLiteralLike(node) || ts.isTemplateLiteralToken(node)) {
        collect(node.text, ast.getLineAndCharacterOfPosition(node.getStart(ast)).line + 1 + offset);
      }
      node.forEachChild(visit);
    };
    visit(ast);
  };
  if (!path.endsWith('.vue')) {
    script(text, 0, path.endsWith('.json') ? ts.ScriptKind.JSON :
      /\.[jt]sx$/.test(path) ? ts.ScriptKind.TSX : ts.ScriptKind.TS);
    return hits;
  }
  const { descriptor } = parse(text, { filename: path });
  for (const block of [descriptor.script, descriptor.scriptSetup]) {
    if (block) script(block.content, block.loc.start.line - 1, block.lang?.endsWith('x') ? ts.ScriptKind.TSX : ts.ScriptKind.TS);
  }
  const visitTemplate = node => {
    for (const prop of node.props ?? []) {
      if (prop.type === 6 && prop.value) collect(prop.value.content, prop.loc.start.line);
      if (prop.type === 7 && prop.exp) script('(' + prop.exp.content + ')', prop.loc.start.line - 1);
    }
    if (node.type === 2) collect(node.content, node.loc.start.line);
    if (node.type === 5) script('(' + node.content.content + ')', node.loc.start.line - 1);
    for (const child of node.children ?? []) visitTemplate(child);
  };
  if (descriptor.template?.ast) visitTemplate(descriptor.template.ast);
  return hits;
}

export function changedLiteralPaths(base, head) {
  const working = head === '--working-tree';
  const paths = args => execFileSync('git', args, { cwd: repo, encoding: 'utf8' }).split('\0').filter(Boolean);
  // A rename to a new path starts at zero, like any other new file.
  const changed = paths(['diff', '--name-only', '-z', '--no-renames', '--diff-filter=AMT',
    base, ...(working ? [] : [head]), '--', sourceRoot]);
  if (working) {
    changed.push(...paths(['ls-files', '-z', '--others', '--exclude-standard', '--', sourceRoot]));
  }
  return changed.filter(path => /\.(?:vue|[cm]?[jt]sx?|json)$/.test(path) &&
    !/\/(?:locales|__tests__|__fixtures__|__mocks__|tests|fixtures)\/|\.(?:spec|test|d)\.[cm]?[jt]sx?$/.test(path));
}

export function gateLocaleLiterals(paths, read, previous, codes) {
  const failures = [];
  let occurrences = 0;
  for (const path of paths) {
    const before = scanLocaleLiterals(path, previous(path) ?? '', codes);
    const hits = scanLocaleLiterals(path, read(path) ?? '', codes);
    occurrences += hits.length;
    if (hits.length <= before.length) continue;
    const oldCounts = new Map();
    for (const { code } of before) oldCounts.set(code, (oldCounts.get(code) ?? 0) + 1);
    let excess = hits.length - before.length;
    for (const { code, line } of hits) {
      const count = oldCounts.get(code) ?? 0;
      if (count) oldCounts.set(code, count - 1);
      else {
        failures.push(`${path}:${line}: use locales.json for locale literal ${code} (${hits.length} > ${before.length} in file)`);
        if (--excess === 0) break;
      }
    }
  }
  return { failures, occurrences };
}
