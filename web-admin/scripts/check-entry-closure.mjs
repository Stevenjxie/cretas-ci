#!/usr/bin/env node
// 首屏入口静态依赖闭包检查（B054）：读 dist/index.html，沿静态 import 走完闭包。
// 用法: node scripts/check-entry-closure.mjs [--dist dist] [--json out.json] [--assert]
// 退出码: 0 通过或仅测量；1 断言失败；2 没量到（dist 缺失/入口找不到/闭包为空）。
import { gzipSync } from 'node:zlib';
import { existsSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const webAdmin = path.resolve(here, '..');

// 静态 import / re-export（不含动态 import()）
const STATIC_IMPORT = /(?:^|[;}\s,])(?:import|export)\s*(?:[^"'`()]*?from\s*)?["'](\.{1,2}\/[^"']+\.js)["']/g;

export function staticImports(code) {
  const out = new Set();
  for (const match of code.matchAll(STATIC_IMPORT)) out.add(match[1]);
  return [...out];
}

export function htmlRoots(html) {
  const roots = new Set();
  for (const match of html.matchAll(/<(?:script|link)\b[^>]*>/g)) {
    const tag = match[0];
    const isModule = /<script\b[^>]*type="module"/.test(tag) || /rel="modulepreload"/.test(tag);
    const ref = /(?:src|href)="([^"]+\.js)"/.exec(tag);
    if (isModule && ref) roots.add(ref[1].replace(/^\//, ''));
  }
  return [...roots];
}

/** 返回 { files: [相对 dist 的路径], missing: [...] }；readFile(rel) 取不到时返回 undefined */
export function closure(roots, readFile) {
  const seen = new Set();
  const missing = [];
  const queue = [...roots];
  while (queue.length) {
    const rel = queue.shift();
    if (seen.has(rel)) continue;
    const code = readFile(rel);
    if (code === undefined) { missing.push(rel); continue; }
    seen.add(rel);
    for (const dep of staticImports(code)) {
      queue.push(path.posix.normalize(path.posix.join(path.posix.dirname(rel), dep)));
    }
  }
  return { files: [...seen], missing };
}

/** 每种语言取一条只在该语言出现的长词条做哨兵，用来判断某语言词条是否进了闭包 */
export function localeSentinels(localesDir) {
  const manifest = JSON.parse(readFileSync(path.join(localesDir, 'locales.json'), 'utf8'));
  const codes = manifest.locales.map((entry) => entry.code);
  const values = new Map();
  for (const code of codes) {
    const file = path.join(localesDir, code, 'common.json');
    const set = new Set();
    for (const value of Object.values(JSON.parse(readFileSync(file, 'utf8')))) {
      if (typeof value === 'string' && value.length >= 14 && !/["\\\n]/.test(value)) set.add(value);
    }
    values.set(code, set);
  }
  const sentinels = {};
  for (const code of codes) {
    const others = codes.filter((other) => other !== code);
    const pick = [...values.get(code)].find((value) => others.every((other) => !values.get(other).has(value)));
    if (!pick) throw new Error(`no unique sentinel for locale ${code}`);
    sentinels[code] = pick;
  }
  return { defaultLocale: manifest.defaultLocale, sentinels };
}

export function measure(distDir, localesDir) {
  const indexPath = path.join(distDir, 'index.html');
  if (!existsSync(indexPath)) return { error: `dist 缺失: ${indexPath}` };
  const roots = htmlRoots(readFileSync(indexPath, 'utf8'));
  if (!roots.length) return { error: 'index.html 里没找到入口模块' };
  const read = (rel) => {
    const file = path.join(distDir, rel);
    return existsSync(file) ? readFileSync(file, 'utf8') : undefined;
  };
  const { files, missing } = closure(roots, read);
  if (!files.length) return { error: '入口闭包为空' };
  let raw = 0;
  let gz = 0;
  let allCode = '';
  for (const rel of files) {
    const buffer = readFileSync(path.join(distDir, rel));
    raw += buffer.length;
    gz += gzipSync(buffer).length;
    allCode += buffer.toString('utf8');
  }
  const { defaultLocale, sentinels } = localeSentinels(localesDir);
  // 哨兵在源码里是 JSON 字符串，产物里可能被转义，这里同时找原文与 JSON 转义形式
  const localesInClosure = Object.keys(sentinels).filter((code) => {
    const escaped = JSON.stringify(sentinels[code]).slice(1, -1);
    return allCode.includes(sentinels[code]) || allCode.includes(escaped);
  });
  const jsAll = readdirSync(path.join(distDir, 'assets')).filter((name) => name.endsWith('.js'));
  return {
    roots,
    chunkCount: files.length,
    rawBytes: raw,
    gzBytes: gz,
    files: files.map((rel) => ({ rel, bytes: statSync(path.join(distDir, rel)).size })),
    pdfLibInClosure: files.some((rel) => /(^|\/)(pdf-lib|jspdf|html2canvas)/.test(rel)),
    pdfLibChunkExists: jsAll.some((name) => name.startsWith('pdf-lib-')),
    defaultLocale,
    localesInClosure,
    missing,
  };
}

export function verdict(result) {
  const failures = [];
  if (result.pdfLibInClosure) failures.push('入口静态闭包含 pdf-lib');
  const extra = result.localesInClosure.filter((code) => code !== result.defaultLocale);
  if (extra.length) failures.push(`入口静态闭包含非默认语言词条: ${extra.join(',')}`);
  if (!result.localesInClosure.includes(result.defaultLocale)) failures.push('入口闭包里没有默认语言词条（仪器或拆分有问题）');
  return failures;
}

function main() {
  const args = process.argv.slice(2);
  const arg = (name, fallback) => (args.includes(name) ? args[args.indexOf(name) + 1] : fallback);
  const distDir = path.resolve(webAdmin, arg('--dist', 'dist'));
  const result = measure(distDir, path.join(webAdmin, 'src/locales'));
  if (result.error) {
    console.error(`ENTRY_CLOSURE_NOT_MEASURED ${result.error}`);
    process.exit(2);
  }
  const failures = verdict(result);
  const json = arg('--json');
  if (json) writeFileSync(json, JSON.stringify({ ...result, failures }, null, 2));
  console.log(`ENTRY_CLOSURE chunks=${result.chunkCount} raw=${result.rawBytes} gz=${result.gzBytes} pdfLib=${result.pdfLibInClosure} locales=${result.localesInClosure.join(',')}`);
  for (const failure of failures) console.error(`ENTRY_CLOSURE_FAIL ${failure}`);
  process.exit(args.includes('--assert') && failures.length ? 1 : 0);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) main();
