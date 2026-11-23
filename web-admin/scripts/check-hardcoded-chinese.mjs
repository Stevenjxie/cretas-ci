import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import { checkI18n } from './i18n/check.mjs';

const han = /\p{Script=Han}/u;
const displayProps = new Set([
  'alt', 'aria-description', 'aria-label', 'button-label', 'cancel-button-text',
  'confirm-button-text', 'content', 'description', 'empty-text', 'heading', 'hint',
  'label', 'message', 'placeholder', 'sub-title', 'subtitle', 'text', 'title',
]);
const displayCall = /^(?:(?:ElMessage|ElNotification|ElMessageBox)(?:\.(?:success|error|warning|info|confirm|alert|prompt))?|(?:window\.)?(?:alert|confirm|prompt)|toast\.add|(?:message|notification)\.(?:success|error|warning|info))$/;
const isDisplayProp = name => displayProps.has(name.replace(/[A-Z]/g, char => '-' + char.toLowerCase()));

function unwrap(node) {
  while (ts.isParenthesizedExpression(node) || ts.isAsExpression(node) || ts.isSatisfiesExpression(node) ||
         ts.isTypeAssertionExpression(node) || ts.isNonNullExpression(node)) {
    node = node.expression;
  }
  return node;
}

function addBindingNames(name, bindings) {
  if (ts.isIdentifier(name)) {
    bindings.add(name.text);
    return;
  }
  for (const element of name.elements) {
    if (ts.isBindingElement(element)) addBindingNames(element.name, bindings);
  }
}

function constInitializer(declaration) {
  if (!declaration || !ts.isVariableDeclaration(declaration) || !declaration.initializer ||
      !ts.isVariableDeclarationList(declaration.parent) || !(declaration.parent.flags & ts.NodeFlags.Const)) return;
  return unwrap(declaration.initializer);
}

function sourceChecker(file) {
  const options = { noLib: true, noResolve: true, allowJs: true, types: [] };
  const host = ts.createCompilerHost(options);
  host.getSourceFile = name => name === file.fileName ? file : undefined;
  return ts.createProgram([file.fileName], options, host).getTypeChecker();
}

function isVueImport(declaration) {
  const clause = ts.isImportSpecifier(declaration) ? declaration.parent.parent : declaration.parent;
  const statement = clause.parent;
  return ts.isImportClause(clause) && !clause.isTypeOnly && ts.isImportDeclaration(statement) &&
    ts.isStringLiteral(statement.moduleSpecifier) && statement.moduleSpecifier.text === 'vue';
}

function isVueRenderCall(node, checker) {
  if (!checker || !ts.isCallExpression(node)) return false;
  const callee = unwrap(node.expression);
  if (ts.isIdentifier(callee)) {
    return checker.getSymbolAtLocation(callee)?.declarations?.some(declaration =>
      ts.isImportSpecifier(declaration) && !declaration.isTypeOnly &&
      (declaration.propertyName ?? declaration.name).text === 'h' && isVueImport(declaration));
  }
  return ts.isPropertyAccessExpression(callee) && callee.name.text === 'h' &&
    checker.getSymbolAtLocation(callee.expression)?.declarations?.some(declaration =>
      ts.isNamespaceImport(declaration) && isVueImport(declaration));
}

function staticText(node, checker, active = new Set()) {
  node = unwrap(node);
  if (ts.isStringLiteralLike(node)) return node.text;
  if (ts.isIdentifier(node)) {
    const declaration = checker.getSymbolAtLocation(node)?.valueDeclaration;
    const initializer = constInitializer(declaration);
    if (!initializer || active.has(declaration)) return;
    active.add(declaration);
    const text = staticText(initializer, checker, active);
    active.delete(declaration);
    return text;
  }
  if (ts.isBinaryExpression(node) && node.operatorToken.kind === ts.SyntaxKind.PlusToken) {
    const left = staticText(node.left, checker, active);
    const right = staticText(node.right, checker, active);
    if (left !== undefined && right !== undefined) return left + right;
  }
}

export function findVisibleChinese(code, path) {
  if (!code.trim()) return [];
  const findings = [];
  const visibleBindings = new Set();
  const visibleLookups = [];
  const bindings = new Map();
  const literalMaps = new Map();
  const templateLoopBindings = new WeakMap();
  const checkers = new Map();
  const scriptLines = new Map();
  const add = (text, line) => {
    const normalized = text.trim().replace(/\s+/g, ' ');
    if (han.test(normalized)) findings.push({ text: normalized, line });
  };
  function expression(node, file, line, trackBindings = false) {
    if (ts.isStringLiteralLike(node) || ts.isTemplateLiteralToken(node)) {
      add(node.text, line);
      return;
    }
    if (ts.isIdentifier(node) && trackBindings) {
      visibleBindings.add(node.text);
      return;
    }
    if (ts.isElementAccessExpression(node) || ts.isPropertyAccessExpression(node)) {
      const target = unwrap(node.expression);
      if (trackBindings && ts.isIdentifier(target)) {
        const index = ts.isPropertyAccessExpression(node) ? node.name : unwrap(node.argumentExpression);
        const key = ts.isPropertyAccessExpression(node) || ts.isStringLiteralLike(index) ||
          ts.isNumericLiteral(index) ? index.text : null;
        visibleLookups.push({ target, file, key });
      }
      return;
    }
    if (ts.isConditionalExpression(node)) {
      expression(node.whenTrue, file, line, trackBindings);
      expression(node.whenFalse, file, line, trackBindings);
      return;
    }
    if (ts.isBinaryExpression(node)) {
      const op = node.operatorToken.kind;
      if ([ts.SyntaxKind.PlusToken, ts.SyntaxKind.BarBarToken, ts.SyntaxKind.QuestionQuestionToken].includes(op)) {
        expression(node.left, file, line, trackBindings);
      } else if (op !== ts.SyntaxKind.AmpersandAmpersandToken) {
        return;
      }
      expression(node.right, file, line, trackBindings);
      return;
    }
    // Each render call is scanned at its own children argument.
    if (isVueRenderCall(node, checkers.get(file)) ||
        (ts.isCallExpression(node) && /^(?:t|\$t|i18n\.global\.t)$/.test(node.expression.getText(file)))) return;
    if (ts.isPropertyAssignment(node)) return expression(node.initializer, file, line, trackBindings);
    node.forEachChild(child => expression(child, file, line, trackBindings));
  }
  function readExpression(source, line, loopBindings) {
    const file = ts.createSourceFile(path + '.ts', '(' + source + ')', ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);
    templateLoopBindings.set(file, loopBindings);
    expression(file, file, line, true);
  }
  function template(node, loopBindings = new Set()) {
    const loop = node.props?.find(prop => prop.type === 7 && prop.name === 'for')?.forParseResult;
    if (loop) {
      loopBindings = new Set(loopBindings);
      // Vue supplies the alias fragments. Parse them as parameters to get binding patterns.
      const aliases = [loop.value, loop.key, loop.index].filter(Boolean).map(alias => alias.content);
      const file = ts.createSourceFile(path + '.ts', `(${aliases.join(', ')}) => {}`,
        ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);
      const statement = file.statements[0];
      if (ts.isExpressionStatement(statement) && ts.isArrowFunction(statement.expression)) {
        for (const parameter of statement.expression.parameters) addBindingNames(parameter.name, loopBindings);
      }
    }
    const line = node.loc?.start.line;
    if (node.type === 2) add(node.content, line);
    if (node.type === 5) readExpression(node.content.content, line, loopBindings);
    for (const prop of node.props ?? []) {
      if (prop.type === 6 && isDisplayProp(prop.name) && prop.value) add(prop.value.content, prop.loc.start.line);
      if (prop.type === 7 && (['text', 'html'].includes(prop.name) ||
          (prop.name === 'bind' && prop.arg?.isStatic && isDisplayProp(prop.arg.content))) && prop.exp) {
        readExpression(prop.exp.content, prop.loc.start.line, loopBindings);
      }
    }
    for (const child of node.children ?? []) template(child, loopBindings);
  }
  function script(content, offset = 0) {
    const kind = path.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS;
    const file = ts.createSourceFile(path.endsWith('.vue') ? path + '.ts' : path, content, ts.ScriptTarget.Latest, true, kind);
    const lineAt = node => offset + file.getLineAndCharacterOfPosition(node.getStart(file)).line + 1;
    const checker = sourceChecker(file);
    checkers.set(file, checker);
    scriptLines.set(file, lineAt);
    function visit(node) {
      const line = lineAt(node);
      if (ts.isVariableDeclaration(node) && ts.isIdentifier(node.name) && node.initializer) {
        bindings.set(node.name.text, { node: node.initializer, file, line });
        const initializer = unwrap(node.initializer);
        if ((node.parent.flags & (ts.NodeFlags.Const | ts.NodeFlags.Let)) &&
            ts.isVariableStatement(node.parent.parent) &&
            ts.isSourceFile(node.parent.parent.parent) && ts.isObjectLiteralExpression(initializer)) {
          literalMaps.set(node.name.text, initializer);
        }
      }
      if (isVueRenderCall(node, checker) && node.arguments.length >= 2) {
        if (node.arguments.length === 2) {
          const children = unwrap(node.arguments[1]);
          if (ts.isIdentifier(children)) {
            // Two arguments can mean props. Resolve references only when they are proven text.
            const text = staticText(children, checker);
            if (text !== undefined) add(text, lineAt(children));
          } else if (!ts.isObjectLiteralExpression(children)) {
            expression(children, file, lineAt(children), true);
          }
        } else {
          for (const children of node.arguments.slice(2)) {
            expression(children, file, lineAt(children), true);
          }
        }
      }
      if (ts.isCallExpression(node) && displayCall.test(node.expression.getText(file))) {
        for (const arg of node.arguments.slice(0, 2)) {
          if (ts.isObjectLiteralExpression(arg)) continue;
          expression(arg, file, line, true);
        }
      }
      if (ts.isPropertyAssignment(node) && (ts.isIdentifier(node.name) || ts.isStringLiteral(node.name)) &&
          isDisplayProp(node.name.text)) {
        expression(node.initializer, file, line, true);
      }
      if (ts.isJsxText(node)) add(node.text, line);
      if (ts.isJsxAttribute(node) && isDisplayProp(node.name.getText(file)) && node.initializer) {
        expression(node.initializer, file, line, true);
      }
      node.forEachChild(visit);
    }
    visit(file);
  }
  if (path.endsWith('.vue')) {
    const { descriptor, errors } = parse(code, { filename: path });
    if (errors.length) throw new Error(`${path}: ${errors.map(String).join(' / ')}`);
    if (descriptor.template?.ast) template(descriptor.template.ast);
    for (const block of [descriptor.script, descriptor.scriptSetup]) {
      if (block) script(block.content, block.loc.start.line - 1);
    }
  } else {
    script(code);
  }
  for (const name of visibleBindings) {
    const binding = bindings.get(name);
    if (binding) expression(binding.node, binding.file, binding.line, true);
  }
  // Resolve displayed keys only against local literal maps. The selector and
  // data read from rows, refs, and API responses are runtime values.
  const displayedMaps = new Map();
  for (const { target, file, key } of visibleLookups) {
    if (templateLoopBindings.get(file)?.has(target.text)) continue;
    const checker = checkers.get(file);
    const map = checker
      ? constInitializer(checker.getSymbolAtLocation(target)?.valueDeclaration)
      : literalMaps.get(target.text);
    if (!map || !ts.isObjectLiteralExpression(map)) continue;
    if (!displayedMaps.has(map)) displayedMaps.set(map, new Set());
    displayedMaps.get(map).add(key);
  }
  for (const [map, keys] of displayedMaps) {
    const lineAt = scriptLines.get(map.getSourceFile());
    for (const property of map.properties) {
      if (!ts.isPropertyAssignment(property)) continue;
      const key = property.name;
      const matches = keys.has(null) ||
        ((ts.isIdentifier(key) || ts.isStringLiteralLike(key) || ts.isNumericLiteral(key)) && keys.has(key.text));
      const value = unwrap(property.initializer);
      if (matches && ts.isStringLiteralLike(value)) add(value.text, lineAt(value));
    }
  }
  return findings;
}

export function addedVisibleChinese(before, after, path) {
  const baseline = new Map();
  for (const { text } of findVisibleChinese(before, path)) baseline.set(text, (baseline.get(text) ?? 0) + 1);
  return findVisibleChinese(after, path).filter(({ text }) => {
    const count = baseline.get(text) ?? 0;
    if (!count) return true;
    baseline.set(text, count - 1);
    return false;
  });
}

export function checksSource(path) {
  return /^web-admin\/src\/.*\.(?:vue|tsx?|jsx?)$/.test(path) &&
    !/\/(?:locales|__tests__|__fixtures__)\/|\.(?:spec|test|d)\.[jt]sx?$/.test(path);
}

function main(base, head) {
  if (!base || !head) throw new Error('Usage: node scripts/check-hardcoded-chinese.mjs --base BASE [HEAD|--working-tree]');
  const readGit = args => execFileSync('git', args, { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 });
  const working = head === '--working-tree';
  const diff = readGit(['diff', '--name-status', '-z', '--find-renames', '--diff-filter=ACMR', base,
    ...(working ? [] : [head]), '--', 'web-admin/src']);
  const entries = diff.split('\0').filter(Boolean);
  if (working) {
    for (const path of readGit(['ls-files', '-z', '--others', '--exclude-standard', '--', 'web-admin/src']).split('\0').filter(Boolean)) {
      entries.push('A', path);
    }
  }
  let scanned = 0;
  let violations = 0;
  for (let i = 0; i < entries.length;) {
    const status = entries[i++];
    const oldPath = entries[i++];
    const path = /^[RC]/.test(status) ? entries[i++] : oldPath;
    if (!checksSource(path)) continue;
    const before = status === 'A' || !checksSource(oldPath) ? '' : readGit(['show', `${base}:${oldPath}`]);
    const after = working ? readFileSync(path, 'utf8') : readGit(['show', `${head}:${path}`]);
    scanned++;
    for (const { text, line } of addedVisibleChinese(before, after, path)) {
      console.error(`${path}:${line}: localize new visible copy: ${text}`);
      violations++;
    }
  }
  console.log(`Checked ${scanned} source files; ${violations} new hardcoded Chinese strings.`);
  const i18nFailed = checkI18n(base, head);
  return violations || i18nFailed ? 1 : 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [first, second, third] = process.argv.slice(2);
  const [base, head] = first === '--base' ? [second, third ?? 'HEAD']
    : first && second ? [first, second]
    : [process.env.I18N_BASE_SHA, first ?? 'HEAD'];
  process.exitCode = main(base, head);
}
