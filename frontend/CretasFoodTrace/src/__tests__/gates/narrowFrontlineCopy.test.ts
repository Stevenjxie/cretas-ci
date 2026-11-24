import fs from 'fs';
import path from 'path';
import ts from 'typescript';

function navigatorFiles(directory: string): string[] {
  return fs.readdirSync(path.resolve(__dirname, '../..', directory), { withFileTypes: true })
    .flatMap(entry => {
      const file = directory + '/' + entry.name;
      if (entry.isDirectory()) return navigatorFiles(file);
      return entry.name.endsWith('Navigator.tsx') ? [file] : [];
    });
}

const screens = [
  'screens/processing/ProductionPlanManagementScreen.tsx',
  ...navigatorFiles('navigation'),
  'screens/quality-inspector/QIRecallCreateScreen.tsx',
  'screens/quality-inspector/QIRecallScreen.tsx',
  'screens/quality-inspector/QIRecallDetailScreen.tsx',
  'screens/dispatcher/plan/UrgentInsertScreen.tsx',
];

const namespaces = [
  ['home', 'frontlineNavigation'],
  ['home', 'navigation'],
  ['processing', 'productionPlanMobile'],
  ['quality', 'recallWork'],
  ['quality', 'recallCreate'],
  ['quality', 'recallStatus'],
  ['dispatcher', 'urgentInsertUi'],
] as const;

function loadCopy(language: string, namespace: string, group: string): Record<string, string> {
  const filename = path.resolve(__dirname, '../../i18n/locales', language, namespace + '.json');
  return JSON.parse(fs.readFileSync(filename, 'utf8'))[group];
}

test.each(namespaces)('%s/%s has equivalent Chinese, English and Italian copy', (namespace, group) => {
  const chinese = loadCopy('zh-CN', namespace, group);
  expect(Object.keys(chinese).length).toBeGreaterThan(0);
  for (const language of ['en-US', 'it-IT']) {
    const translated = loadCopy(language, namespace, group);
    expect(Object.keys(translated).sort()).toEqual(Object.keys(chinese).sort());
    for (const [key, value] of Object.entries(translated)) {
      expect(value.trim()).not.toHaveLength(0);
      expect(value).not.toMatch(/\p{Script=Han}/u);
      const fields = (message: string) => (message.match(/{{\s*\w+\s*}}/g) ?? []).sort();
      expect(fields(value)).toEqual(fields(chinese[key]!));
    }
  }
});

test.each(screens)('%s keeps Chinese text in locale resources', (file) => {
  const source = ts.createSourceFile(
    file, fs.readFileSync(path.resolve(__dirname, '../..', file), 'utf8'), ts.ScriptTarget.Latest, true,
  );
  const literals: string[] = [];
  function visit(node: ts.Node) {
    if ((ts.isStringLiteralLike(node) || ts.isTemplateLiteralToken(node) || ts.isJsxText(node))
      && /\p{Script=Han}/u.test(node.text)) {
      const { line } = source.getLineAndCharacterOfPosition(node.getStart(source));
      literals.push(`${line + 1}: ${node.text.trim()}`);
    }
    ts.forEachChild(node, visit);
  }
  visit(source);
  expect(literals).toEqual([]);
});
