#!/usr/bin/env node

import path from 'node:path';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { describeHarness, resolveScenarios, runSuiteWithPage } = require('./core/run-suite.js');
const questionSet = require('./scenarios/factory-analysis-question-set-readonly');

function parseArgs(argv) {
  const options = { scenarios: [], scenarioFiles: [], viewport: { width: 1440, height: 900 } };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === '--headed') options.headed = true;
    else if (arg === '--production-readonly') options.productionReadonly = true;
    else if (arg === '--dry-run') options.dryRun = true;
    else if (arg === '--scenario') options.scenarios.push(...String(argv[++index] || '').split(',').filter(Boolean));
    else if (arg === '--scenario-file') {
      const file = argv[++index];
      if (!file || !path.isAbsolute(file)) throw new Error('--scenario-file requires an absolute path');
      options.scenarioFiles.push(file);
    }
    else if (arg === '--viewport') {
      const value = argv[++index] || '';
      const match = /^(\d+)x(\d+)$/.exec(value);
      if (!match || [Number(match[1]), Number(match[2])].some(n => n < 320 || n > 3840)) throw new Error('--viewport requires WIDTHxHEIGHT, each between 320 and 3840');
      options.viewport = { width: Number(match[1]), height: Number(match[2]) };
    }
    else if (arg === '--base-url') options.baseUrl = argv[++index];
    else if (arg === '--evidence-dir') options.evidenceDir = argv[++index];
    else if (arg === '--questions-file') {
      options.questionsFile = argv[++index];
      if (!options.questionsFile || options.questionsFile.startsWith('--')) throw new Error('--questions-file requires a path');
    }
    else throw new Error(`Unknown argument: ${arg}`);
  }
  return options;
}

function isProductionLike(baseUrl) {
  const url = new URL(baseUrl);
  return !['localhost', '127.0.0.1', '::1'].includes(url.hostname);
}

async function loadChromium() {
  for (const name of ['playwright', '@playwright/test']) {
    try {
      const module = await import(name);
      if (module.chromium) return module.chromium;
    } catch {}
  }
  throw new Error('Project Playwright runtime is unavailable. Run npm ci at the repository root; do not install a separate harness dependency tree.');
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const baseUrl = args.baseUrl || process.env.E2E_ADMIN_URL || 'http://localhost:5173';
  const productionReadonly = args.productionReadonly || isProductionLike(baseUrl);
  const cards = args.scenarioFiles.map(file => {
    const scenario = require(file);
    if (!scenario || typeof scenario.id !== 'string' || !/^card-[a-z0-9-]+-readonly$/.test(scenario.id) || typeof scenario.run !== 'function') {
      throw new Error(`Invalid card scenario ${file}: expected { id: card-...-readonly, run(ctx) }`);
    }
    if (scenario.allowsChartInsight !== undefined && typeof scenario.allowsChartInsight !== 'boolean') {
      throw new Error(`Invalid card scenario ${file}: allowsChartInsight must be a boolean`);
    }
    if (scenario.factoryAnalysisQuestions !== undefined) questionSet.validateQuestions(scenario.factoryAnalysisQuestions);
    return { id: scenario.id, run: scenario.run,
      ...(scenario.allowsChartInsight !== undefined ? { allowsChartInsight: scenario.allowsChartInsight } : {}),
      ...(scenario.factoryAnalysisQuestions !== undefined ? { factoryAnalysisQuestions: [...scenario.factoryAnalysisQuestions] } : {}),
    };
  });
  const selected = [...args.scenarios, ...cards];
  const scenarios = resolveScenarios(selected);
  const questionsFile = args.questionsFile || process.env.E2E_FACTORY_ANALYSIS_QUESTIONS_FILE;
  const questionSetSelected = scenarios.includes(questionSet);
  let factoryAnalysisQuestions;
  if (questionSetSelected && (questionsFile || !args.dryRun)) {
    if (!questionsFile) throw new Error('Set --questions-file or E2E_FACTORY_ANALYSIS_QUESTIONS_FILE');
    const content = await readFile(questionsFile, 'utf8');
    factoryAnalysisQuestions = questionSet.parseQuestionFile(content, /\.md$/iu.test(questionsFile));
  }
  if (args.dryRun) {
    console.log(JSON.stringify({ ...describeHarness(), baseUrl, productionReadonly, selectedScenarios: scenarios.map(s => s.id), viewport: args.viewport,
      ...(factoryAnalysisQuestions ? { questionCount: factoryAnalysisQuestions.length } : {}),
    }, null, 2));
    return;
  }

  const expectedFactoryId = process.env.E2E_FACTORY_ID || 'F006';
  for (const scenario of scenarios) scenario.validateFactory?.(expectedFactoryId);
  const isLiushanmen = expectedFactoryId === 'LIUSHANMEN';
  const username = isLiushanmen ? process.env.TEST_LIUSHANMEN_ADMIN_USER : process.env.E2E_USERNAME;
  const password = isLiushanmen ? process.env.TEST_LIUSHANMEN_ADMIN_PASS : process.env.E2E_PASSWORD;
  if (!username || !password) {
    throw new Error(isLiushanmen
      ? 'TEST_LIUSHANMEN_ADMIN_USER and TEST_LIUSHANMEN_ADMIN_PASS are required from a gitignored environment source'
      : 'E2E_USERNAME and E2E_PASSWORD are required from a gitignored environment source');
  }
  const runId = new Date().toISOString().replace(/[:.]/g, '-');
  const evidenceDir = path.resolve(args.evidenceDir || path.join('.playwright-mcp', 'production-readonly', runId));
  const chromium = await loadChromium();
  const browser = await chromium.launch({ headless: !(args.headed || productionReadonly) });
  const context = await browser.newContext({ viewport: args.viewport });
  const page = await context.newPage();
  try {
    const report = await runSuiteWithPage(page, {
      baseUrl,
      evidenceDir,
      scenarios: selected,
      username,
      password,
      expectedUsername: isLiushanmen ? username : process.env.E2E_EXPECTED_USERNAME || 'f006_admin',
      expectedFactoryId,
      factoryAnalysisQuestions,
      operatingReportId: process.env.E2E_OPERATING_REPORT_ID,
      expectedRole: process.env.E2E_EXPECTED_ROLE || null,
      factoryAccessFactoryId: process.env.E2E_FACTORY_ACCESS_TARGET || null,
      factoryAccessCases: process.env.E2E_FACTORY_ACCESS_CASES ? JSON.parse(process.env.E2E_FACTORY_ACCESS_CASES) : null,
      materialRequisition: process.env.E2E_MATERIAL_REQUISITION ? JSON.parse(process.env.E2E_MATERIAL_REQUISITION) : null,
      allowMobileOnlyLanding: process.env.E2E_EXPECT_MOBILE_ONLY === '1',
      productionReadonly,
    });
    console.log(JSON.stringify({
      runId: report.runId,
      evidence: report.evidence,
      scenarios: report.scenarios.map(({ scenario, result }) => ({ scenario, result })),
      blockedMutationAttempts: report.blockedMutationAttempts.length,
      actualBusinessWrites: report.actualBusinessWrites,
      exitCode: report.exitCode,
    }, null, 2));
    process.exitCode = report.exitCode;
  } finally {
    await context.close();
    await browser.close();
  }
}

main().catch((error) => {
  console.error(`[production-readonly] ${error.message}`);
  process.exitCode = 1;
});
