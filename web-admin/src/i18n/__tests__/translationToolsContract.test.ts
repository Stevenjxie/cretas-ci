import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
// @ts-expect-error Node CLI module is outside the browser TypeScript project.
import { gateLocaleLiterals, scanLocaleLiterals } from '../../../scripts/i18n/locale-literals.mjs';
// @ts-expect-error Node CLI module is outside the browser TypeScript project.
import { catalogStatus, gateCatalogs } from '../../../scripts/i18n/status.mjs';
// @ts-expect-error Node CLI module is outside the browser TypeScript project.
import { readGlossary, readManifest, sourceHash, validateTranslation } from '../../../scripts/i18n/catalogs.mjs';

const cli = resolve('scripts/i18n/cli.mjs');

describe('i18n maintenance tools', () => {
  it('requires a model-facing name in both the manifest and the add command', () => {
    const manifest = readManifest();
    delete manifest.locales[0].modelName;
    expect(() => readManifest(() => JSON.stringify(manifest))).toThrow(/missing modelName/);
    const result = spawnSync(process.execPath, [cli, 'add', '--locale', 'de-DE'], { encoding: 'utf8' });
    expect(result.stderr).toContain('add requires --modelName');
    expect(result.status).toBe(2);
  });

  it('finds locale literals in TS and Vue AST, including a language outside the manifest', () => {
    const vue = '<template><span v-if="locale === \'es-MX\'" lang="en-US">{{ `it-IT` }}</span></template>' +
      '<script setup>const name = "zh\\u002dCN"; // "fr-FR"\n</script>';
    expect(scanLocaleLiterals('probe.vue', vue, ['zh-CN', 'en-US', 'it-IT'])
      .map(({ code }: { code: string }) => code)).toEqual(['zh-CN', 'es-MX', 'en-US', 'it-IT']);
  });

  it('rejects a new stale enabled translation, reports draft and accepts modules improving under the baseline', () => {
    const manifest = { defaultLocale: 'zh-CN', locales: [
      { code: 'zh-CN', status: 'enabled' }, { code: 'en-US', status: 'enabled' }, { code: 'de-DE', status: 'draft' },
    ] };
    const oldSource = { 'common.label': '原文', 'common.other': '其他' };
    const source = { ...oldSource, 'common.label': '新原文' };
    const path = 'web-admin/src/locales/';
    const glossary = {};
    const previous = (file: string) => {
      if (file === path + 'zh-CN/common.json') return JSON.stringify(oldSource);
      if (file === path + 'en-US/common.json') return '{"common.label":"Label"}';
    };
    const read = (file: string) => {
      if (file === path + 'zh-CN/common.json') return JSON.stringify(source);
      if (file === path + 'en-US/common.json') return '{"common.label":"Label","common.other":"Other"}';
      if (file === path + 'de-DE/common.json') return '{"common.label":"{extra}"}';
    };
    const base = catalogStatus({ manifest, read: previous, glossary, modules: ['common'] });
    const current = catalogStatus({ manifest, read, previous, glossary, modules: ['common'] });
    expect(current[0].counts).toMatchObject({ missing: 0, stale: 1 });
    expect(current[1].counts).toMatchObject({ missing: 1, placeholder: 1 });
    expect(gateCatalogs(current, base))
      .toEqual(expect.arrayContaining([expect.stringContaining('common.label: 中文原文已变更')]));
    const reviewed = catalogStatus({ manifest, previous, glossary, modules: ['common'],
      read: (file: string) => file === path + 'en-US/.source-hashes/common.json'
        ? JSON.stringify({ 'common.label': sourceHash(source['common.label']) }) : read(file) });
    expect(gateCatalogs(reviewed, base)).toEqual([]);
    const missing = catalogStatus({ manifest, read: previous, glossary, modules: ['common'] });
    expect(gateCatalogs(missing, reviewed))
      .toContain('en-US/common missing: 1 > 0');
    expect(gateCatalogs(missing, missing)).toContain('en-US/common missing: 1 > 0');
  });

  it('limits literal growth per path and gives new paths a zero allowance', () => {
    const oldPath = 'old.ts';
    const newPath = 'new.ts';
    const paths = [oldPath, newPath];
    const previous = (path: string) => path === oldPath ? 'const locale = "en-US"' : undefined;
    const read = (path: string) => path === oldPath ? 'const locale = "it-IT"' : 'const locale = "en-US"';
    const { failures } = gateLocaleLiterals(paths, read, previous, ['en-US', 'it-IT']);
    expect(failures).toEqual([expect.stringContaining('new.ts:1: use locales.json for locale literal en-US (1 > 0')]);
  });

  it('limits individual terminology violations per locale and module', () => {
    const manifest = { defaultLocale: 'zh-CN', locales: [
      { code: 'zh-CN', status: 'enabled' }, { code: 'en-US', status: 'enabled' },
    ] };
    const glossary = { 工单: { 'en-US': 'work order', disallowed: { 'en-US': ['job order', 'job ticket'] } } };
    const snapshot = (translation: string) => catalogStatus({
      manifest, glossary, modules: ['common', 'production'],
      read: (path: string) => path.includes('/.source-hashes/') ? undefined
        : JSON.stringify({ label: path.includes('/zh-CN/') ? '工单' : translation }),
    });
    const base = snapshot('Job order');
    expect(gateCatalogs(snapshot('Job ticket'), base)).toEqual([]);
    expect(gateCatalogs(snapshot('Job order and job ticket'), base)).toEqual([
      'en-US/common terminology: 3 > 2',
      'en-US/production terminology: 3 > 2',
    ]);
  });

  it('requires approved terms and rejects their disallowed alternatives', () => {
    const glossary = { 工单: { 'en-US': 'work order', disallowed: { 'en-US': ['job order'] } } };
    expect(validateTranslation('打开工单', 'Open work order', glossary, 'en-US')).toEqual({});
    expect(validateTranslation('打开工单', 'Open job order', glossary, 'en-US').terminology)
      .toEqual(['工单：禁用译法 job order', '工单：应使用 work order']);
  });

  it('accepts Italian grammatical variants while keeping terminology and disallowed checks', () => {
    const glossary = readGlossary();
    for (const translation of [
      'Registrare la produzione', 'Gli operatori registrano la produzione',
      'Usare la registrazione effettiva della produzione',
    ]) {
      expect(validateTranslation('报工', translation, glossary, 'it-IT')).toEqual({});
    }
    expect(validateTranslation('实际产出', 'Quantità effettivamente prodotte', glossary, 'it-IT')).toEqual({});
    expect(validateTranslation('报工', 'Registrazione', glossary, 'it-IT').terminology)
      .toEqual(['报工：应使用 registrazione della produzione']);
    expect(validateTranslation('工序报工', 'Registrare la produzione per fase di produzione (passo di produzione)', glossary, 'it-IT').terminology)
      .toEqual(['工序：禁用译法 passo di produzione']);
  });

  it('limits Italian alternatives for production routing and per-step reporting to the source phrase', () => {
    const glossary = readGlossary();
    expect(validateTranslation('预览工序路线', 'Visualizzare l’anteprima del ciclo di produzione', glossary, 'it-IT')).toEqual({});
    expect(validateTranslation('免工序报工', 'Registrazione della produzione senza dettaglio per fase', glossary, 'it-IT')).toEqual({});
    expect(validateTranslation('逐道工序报工', 'Registrazione della produzione per fase', glossary, 'it-IT')).toEqual({});
    expect(validateTranslation('工序', 'Ciclo di produzione', glossary, 'it-IT').terminology)
      .toEqual(['工序：应使用 fase di produzione']);
    expect(validateTranslation('工序路线', 'Ciclo di produzione (passo di produzione)', glossary, 'it-IT').terminology)
      .toEqual(['工序：禁用译法 passo di produzione']);
  });

  it.each([
    ['投入物料', '投入数量', 'Input material', 'Materiale in ingresso'],
    ['产出品', '产出数量', 'Output product', 'Prodotto in uscita'],
  ])('allows the column heading %s without accepting it for the quantity column', (heading, quantity, english, italian) => {
    const glossary = readGlossary();
    expect(validateTranslation(heading, english, glossary, 'en-US')).toEqual({});
    expect(validateTranslation(heading, italian, glossary, 'it-IT')).toEqual({});
    expect(validateTranslation(quantity, english, glossary, 'en-US').terminology).toHaveLength(1);
    expect(validateTranslation(quantity, italian, glossary, 'it-IT').terminology).toHaveLength(1);
    expect(validateTranslation(heading + ' · 工序', italian + ' · passo di produzione', glossary, 'it-IT').terminology)
      .toContain('工序：禁用译法 passo di produzione');
  });

  it('imports the flat translation-line format and aggregates every rejected message without writing it', () => {
    const dir = mkdtempSync(join(tmpdir(), 'cretas-i18n-'));
    try {
      const input = join(dir, 'web-common.en-US.json');
      const output = join(dir, 'validated');
      writeFileSync(input, JSON.stringify({
        'common.language.effective': 'Invalid {wrong}',
        'common.login.welcome': 'Welcome to the portal',
        'common.login.account': '账号',
        'common.invalid_key': 'Unknown key',
      }));
      const result = spawnSync(process.execPath, [cli, 'import', '--input', input, '--out', output], { encoding: 'utf8' });
      expect(result.stderr).toContain('common common.language.effective: 占位符不一致');
      expect(result.stderr).toContain('common common.login.account: 译文含源语言汉字');
      expect(result.stderr).toContain('common common.invalid_key: 未知源词条');
      expect(result.status).toBe(1);
      expect(result.stdout).toContain('1 accepted, 3 rejected');
      const merged = JSON.parse(readFileSync(join(output, 'common.en-US.json'), 'utf8'));
      expect(merged['common.login.welcome']).toBe('Welcome to the portal');
      expect(merged['common.language.effective']).toContain('{language}');
      expect(merged['common.login.account']).not.toBe('账号');
      expect(merged).not.toHaveProperty('common.invalid_key');
    } finally {
      rmSync(dir, { recursive: true });
    }
  });
});
