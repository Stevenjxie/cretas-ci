import { describe, expect, it } from 'vitest';
import { closure, htmlRoots, staticImports, verdict } from '../../../scripts/check-entry-closure.mjs';

// 产物闸（scripts/check-entry-closure.mjs，CI 在 npm run build 之后 --assert 运行）的判定逻辑单测：
// 用合成产物证明「入口静态闭包含 pdf-lib / 含非默认语言词条」会红、动态 import 不算静态依赖。
const files: Record<string, string> = {
  'assets/index-a.js': 'import{_ as W}from"./pdf-lib-b.js";import"./vendor-c.js";const lazy=()=>import("./lazy-d.js");',
  'assets/pdf-lib-b.js': 'export{x as _}',
  'assets/vendor-c.js': 'export*from"./deep-e.js";',
  'assets/deep-e.js': 'export const e=1',
  'assets/lazy-d.js': 'import"./only-lazy-f.js"',
  'assets/only-lazy-f.js': 'export const f=1',
};
const read = (rel: string) => files[rel];

describe('入口静态闭包闸', () => {
  it('静态 import / re-export 全部走到，动态 import() 不算', () => {
    expect(staticImports(files['assets/index-a.js'])).toEqual(['./pdf-lib-b.js', './vendor-c.js']);
    const { files: reached, missing } = closure(['assets/index-a.js'], read);
    expect(reached.sort()).toEqual(['assets/deep-e.js', 'assets/index-a.js', 'assets/pdf-lib-b.js', 'assets/vendor-c.js']);
    expect(missing).toEqual([]);
  });

  it('从 index.html 取入口与 modulepreload', () => {
    const html = '<script src="/amap-config.js"></script><script type="module" crossorigin src="/assets/index-a.js"></script><link rel="modulepreload" crossorigin href="/assets/vendor-c.js">';
    expect(htmlRoots(html)).toEqual(['assets/index-a.js', 'assets/vendor-c.js']);
  });

  it('闭包含 pdf-lib 或非默认语言词条时判红，干净时判绿', () => {
    const clean = { pdfLibInClosure: false, defaultLocale: 'zh-CN', localesInClosure: ['zh-CN'] };
    expect(verdict(clean)).toEqual([]);
    expect(verdict({ ...clean, pdfLibInClosure: true })).toEqual(['入口静态闭包含 pdf-lib']);
    expect(verdict({ ...clean, localesInClosure: ['zh-CN', 'en-US', 'it-IT'] })[0]).toMatch(/en-US,it-IT/);
    // 仪器自检：默认语言词条都看不到说明探针失效，不能当绿
    expect(verdict({ ...clean, localesInClosure: [] })[0]).toMatch(/仪器/);
  });
});
