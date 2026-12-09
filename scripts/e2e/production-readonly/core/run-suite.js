'use strict';

const { establishCleanSession } = require('./clean-session');
const { performUiLogin } = require('./ui-login');
const { installMutationGuard } = require('./mutation-guard');
const { installNetworkRecorder } = require('./network-recorder');
const { installConsoleRecorder } = require('./console-recorder');
const { createScreenshotWriter } = require('./screenshot');
const { writeEvidence } = require('./evidence-writer');
const { createScenarioResult, assertScenarioResult } = require('./result-schema');
const { sanitizeValue } = require('./sanitizer');
const { pathnameOf } = require('./url-utils');
const { runParallelSuites } = require('./parallel-run');
const { isFactoryAnalysisUrl } = require('../config/factory-analysis-scope');
const { READONLY_POST_WHITELIST, chartInsightReadonlyPost } = require('../config/readonly-post-whitelist');
const questionSet = require('../scenarios/factory-analysis-question-set-readonly');
const lsmAnalytics = require('../scenarios/lsm-production-analytics-readonly');

const SCENARIOS = [
  require('../scenarios/platform-factory-access-readonly'),
  require('../scenarios/smartbi-factory-analysis-readonly'),
  questionSet,
  lsmAnalytics.dataAnalysis,
  lsmAnalytics.cost,
  lsmAnalytics.dashboard,
  require('../scenarios/lsm-smartbi-menu-readonly'),
  require('../scenarios/smartbi-catalog-matrix-readonly'),
  require('../scenarios/smartbi-factory-readonly'),
  require('../scenarios/smartbi-guided-readonly'),
  require('../scenarios/smartbi-focused-acceptance-readonly').commerceJoint,
  require('../scenarios/smartbi-focused-acceptance-readonly').purchaseInventory,
  require('../scenarios/smartbi-focused-acceptance-readonly').legacyKpi,
  require('../scenarios/smartbi-parallel-recovery-readonly'),
  require('../scenarios/quality-standard-readonly'),
  require('../scenarios/smartbi-scale-readonly'),
  require('../scenarios/scheduling-capabilities-readonly').create,
  require('../scenarios/scheduling-capabilities-readonly').workers,
  require('../scenarios/proposal-comparison-readonly'),
  require('../scenarios/proposal-comparison-readonly').denied,
  require('../scenarios/decision-history-review-readonly'),
  require('../scenarios/decision-recommendation-replay-readonly'),
  require('../scenarios/plan-concurrent-readiness-readonly'),
  require('../scenarios/supply-box-exposure-readonly'),
  require('../scenarios/table-top-scroll-readonly').sales,
  require('../scenarios/table-top-scroll-readonly').purchase,
  require('../scenarios/table-top-scroll-readonly').transfer,
  require('../scenarios/workspace-sidebar-readonly'),
  require('../scenarios/sidebar-motion-readonly'),
  require('../scenarios/merged-order-state-readonly'),
  require('../scenarios/order-entry-readonly').purchase,
  require('../scenarios/order-entry-readonly').sales,
  require('../scenarios/order-entry-readonly').salesHeaders,
  require('../scenarios/order-entry-readonly').labelHeaders,
  require('../scenarios/table-grid-readonly').sales,
  require('../scenarios/table-grid-readonly').label,
  require('../scenarios/transfer-draft-readonly'),
  require('../scenarios/workspace-capacity-readonly'),
  require('../scenarios/workspace-duplicate-readonly'),
  require('../scenarios/workspace-r3-readonly'),
  require('../scenarios/factory-management-workspaces-readonly'),
  require('../scenarios/factory-management-workspaces-readonly').denied,
  require('../scenarios/yield-header-r3-readonly'),
  require('../scenarios/finished-inventory-filter-readonly'),
  require('../scenarios/sales-date-draft-readonly'),
  require('../scenarios/workflow-viewport-readonly'),
  require('../scenarios/visual-unverified-followup-readonly'),
  require('../scenarios/production-boards-readonly'),
  require('../scenarios/tenant-isolation'),
  require('../scenarios/bom-readonly'),
  require('../scenarios/bom-cost-caliber-readonly'),
  require('../scenarios/bom-canvas-overlay-readonly'),
  require('../scenarios/purchasing-readonly'),
  require('../scenarios/finance-readonly'),
  require('../scenarios/supplier-readonly'),
  require('../scenarios/ai-readonly'),
  require('../scenarios/operating-report-export-readonly'),
  require('../scenarios/workflow-readonly'),
  require('../scenarios/production-plan-routing-readonly'),
  require('../scenarios/material-consumption-price-mask-readonly'),
  require('../scenarios/role-menu-census-readonly'),
  require('../scenarios/f006-demo-menu-readonly'),
  require('../scenarios/f006-demo-menu-readonly').existing,
  require('../scenarios/label-qc-readonly'),
  require('../scenarios/sales-order-lifecycle-readonly'),
  require('../scenarios/material-requisition-closed-readonly'),
  require('../scenarios/ui-stability'),
  require('../scenarios/visual-page-census-readonly'),
  require('../scenarios/digital-specialists-readonly'),
];

function describeHarness() {
  return {
    name: 'cretas-production-readonly',
    scenarios: SCENARIOS.map((scenario) => scenario.id),
    defaultScenarios: SCENARIOS
      .filter((scenario) => scenario.defaultEnabled !== false)
      .map((scenario) => scenario.id),
    safety: {
      requestInterception: 'before-send',
      guardedMethods: ['POST', 'PUT', 'PATCH', 'DELETE'],
      defaultLogin: 'UI',
      actualBusinessWritesRequired: 0,
    },
  };
}

function reportExitCode(report) {
  if (!report.safetyPassed) return 1;
  if (report.scenarios.some(({ questionSet: set }) => set?.attempted > 0 && set.answered === 0)) return 2;
  return report.scenarios.some(scenario => scenario.result !== 'PASS') ? 1 : 0;
}

function resolveScenarios(requested) {
  if (!requested || requested.length === 0) {
    return SCENARIOS.filter((scenario) => scenario.defaultEnabled !== false);
  }
  const ids = Array.isArray(requested) ? requested : String(requested).split(',');
  return ids.map((id) => {
    if (id && typeof id.id === 'string' && typeof id.run === 'function') return id;
    const scenario = SCENARIOS.find((candidate) => candidate.id === id.trim());
    if (!scenario) throw new Error(`Unknown scenario: ${id}. Available: ${SCENARIOS.map((item) => item.id).join(', ')}`);
    return scenario;
  });
}

async function runSuiteWithPage(page, options = {}) {
  if (options.parallelRuns) return runParallelSuites(page, options, runSuiteWithPage);
  const context = page.context();
  const baseUrl = String(options.baseUrl || 'https://admin.cretaceousfuture.com').replace(/\/$/, '');
  const expectedUsername = options.expectedUsername || 'f006_admin';
  const expectedFactoryId = options.expectedFactoryId || 'F006';
  const runId = options.runId || new Date().toISOString().replace(/[:.]/g, '-');
  const evidenceDir = options.evidenceDir || `.playwright-mcp/production-readonly/${runId}`;
  const scenarioRef = { value: 'bootstrap' };
  const selectedScenarios = resolveScenarios(options.scenarios);
  let loginEvidence;
  const chartInsightEntry = chartInsightReadonlyPost(
    baseUrl,
    () => selectedScenarios.some(s => s.allowsChartInsight && s.id === scenarioRef.value),
    () => loginEvidence?.responseFactoryId,
  );

  // The guard is installed before any target-origin navigation or login.
  const mutationGuard = await installMutationGuard(context, {
    scenarioRef,
    readonlyPostWhitelist: [...READONLY_POST_WHITELIST, chartInsightEntry],
    allowMutationShape(classification, method, url, body) {
      const card = selectedScenarios.find(s => s.id === scenarioRef.value && Array.isArray(s.factoryAnalysisQuestions));
      if (scenarioRef.value !== questionSet.id && !card) return true;
      if (classification.kind === 'readonly-post' && classification.entry.id !== 'smartbi-factory-analysis') return true;
      return classification.entry?.id === 'smartbi-factory-analysis' && method === 'POST'
        && new URL(url).origin === new URL(baseUrl).origin && isFactoryAnalysisUrl(url, expectedFactoryId)
        && typeof scenarioRef.factoryAnalysisQuestion === 'string'
        && body.source === 'business' && body.question === scenarioRef.factoryAnalysisQuestion
        && (!card || card.factoryAnalysisQuestions.includes(body.question));
    },
  });
  // Opt out of optional UI telemetry at its source. Its POST remains a guarded
  // mutation, and older deployed applications that ignore this marker still fail.
  await context.addInitScript(() => {
    window.__CRETAS_READONLY_HARNESS__ = true;
  });
  const network = installNetworkRecorder(context, {
    ...options.network,
    includeNonApiHttpErrors: options.network?.includeNonApiHttpErrors
      || selectedScenarios.some(scenario => scenario.includeNonApiHttpErrors),
  });
  const consoleRecorder = installConsoleRecorder(context, options.console || {});
  const screenshot = createScreenshotWriter(page, evidenceDir, { sensitiveTexts: [expectedUsername] });
  const startedAt = Date.now();
  const startedAtIso = new Date(startedAt).toISOString();
  const results = [];

  try {
    try {
      for (const scenario of selectedScenarios) scenario.validateFactory?.(expectedFactoryId);
      if (selectedScenarios.includes(questionSet)) questionSet.validateQuestions(options.factoryAnalysisQuestions);
      scenarioRef.value = 'clean-session';
      await establishCleanSession(page, baseUrl);
      scenarioRef.value = 'ui-login';
      loginEvidence = await performUiLogin(page, {
        username: options.username,
        password: options.password,
        expectedUsername,
        expectedFactoryId,
        requireFactoryResponseProof: selectedScenarios.some(scenario => scenario.validateFactory || scenario.allowsChartInsight),
        expectedRole: options.expectedRole,
        allowMobileOnlyLanding: options.allowMobileOnlyLanding,
        appMountTimeoutMs: options.appMountTimeoutMs,
      });
      // Finish reading landing-page responses before the next full navigation
      // invalidates their browser resource handles. Missing bodies stay errors.
      await network.settle();
      await network.flush();

      const scenarioContext = {
        page,
        context,
        baseUrl,
        expectedUsername,
        expectedFactoryId,
        loginEvidence,
        factoryAccessFactoryId: options.factoryAccessFactoryId,
        factoryAccessCases: options.factoryAccessCases,
        factoryAnalysisSubjectId: options.factoryAnalysisSubjectId,
        factoryAnalysisUploadedJoint: options.factoryAnalysisUploadedJoint,
        factoryAnalysisLifecycle: options.factoryAnalysisLifecycle,
        factoryAnalysisQuestions: options.factoryAnalysisQuestions,
        factoryAnalysisQuestionTimeoutMs: options.factoryAnalysisQuestionTimeoutMs,
        factoryCatalogFamilies: options.factoryCatalogFamilies,
        factoryCatalogCandidateIds: options.factoryCatalogCandidateIds,
        factoryCatalogSubjectId: options.factoryCatalogSubjectId,
        smartbiCommerceJoint: options.smartbiCommerceJoint,
        smartbiPurchaseInventory: options.smartbiPurchaseInventory,
        smartbiLegacyKpi: options.smartbiLegacyKpi,
        smartbiScale: options.smartbiScale,
        materialRequisition: options.materialRequisition,
        decisionReplay: options.decisionReplay,
        planReadiness: options.planReadiness,
        supplyImpact: options.supplyImpact,
        scenarioRef,
        mutationGuard,
        network,
        consoleRecorder,
        screenshot,
        evidenceDir,
        operatingReportId: options.operatingReportId,
      };
      for (const scenario of selectedScenarios) {
        const before = mutationGuard.snapshot();
        if (before.actualBusinessWrites || before.blockedMutationAttempts.length) break;
        scenarioRef.value = scenario.id;
        const scenarioResult = await scenario.run(scenarioContext);
        results.push(scenarioResult);
        const after = mutationGuard.snapshot();
        if (after.actualBusinessWrites || after.blockedMutationAttempts.length) break;
      }
    } catch (error) {
      const failure = createScenarioResult(scenarioRef.value || 'bootstrap', page.url());
      failure.result = 'TOOL_ERROR';
      failure.rootCauseClass = 'tool';
      const visibleText = String(await page.locator('body').innerText().catch(() => ''));
      failure.pageEvidence.push({
        error: String(error?.message || error),
        bodyTextLength: visibleText.length,
        finalPath: (() => { try { return pathnameOf(page.url()); } catch { return ''; } })(),
      });
      try { failure.screenshots.push(await screenshot(`${failure.scenario}-failure`)); } catch {}
      failure.durationMs = Date.now() - startedAt;
      results.push(assertScenarioResult(failure));
    }
    await network.flush();

    const guardReport = mutationGuard.snapshot();
    const networkReport = network.snapshot();
    if (networkReport.bodyReadErrors.length) {
      const failure = createScenarioResult('network-evidence-read', page.url());
      failure.result = 'TOOL_ERROR';
      failure.rootCauseClass = 'tool';
      failure.pageEvidence.push({ reason: 'Response evidence could not be read completely', bodyReadErrors: networkReport.bodyReadErrors });
      failure.durationMs = Date.now() - startedAt;
      results.push(assertScenarioResult(failure));
    }
    const consoleReport = consoleRecorder.snapshot();
    const report = {
      runId,
      baseUrl,
      productionReadonly: true,
      startedAt: startedAtIso,
      durationMs: Date.now() - startedAt,
      tenant: {
        username: loginEvidence?.username || null,
        factoryId: loginEvidence?.factoryId || null,
        factoryName: loginEvidence?.factoryName || null,
      },
      scenarios: results,
      authRequests: guardReport.authRequests,
      readonlyPostRequests: guardReport.readonlyPostRequests,
      blockedMutationAttempts: guardReport.blockedMutationAttempts,
      actualBusinessWriteRequests: guardReport.actualBusinessWriteRequests,
      actualBusinessWrites: guardReport.actualBusinessWrites,
      suppressedTelemetryRequests: guardReport.suppressedTelemetryRequests,
      network: networkReport,
      console: consoleReport,
      priorities: options.priorities || { P0: [], P1: [], P2: [] },
      safetyPassed: guardReport.actualBusinessWrites === 0 && guardReport.blockedMutationAttempts.length === 0,
    };
    let actorProof = { factoryId: '', actorId: '', matchesExpectedUsername: false, matchesExpectedActorId: false };
    if (loginEvidence) try {
      actorProof = await page.evaluate((expected) => {
      const value = JSON.parse(localStorage.getItem('cretas_user') || '{}');
      const actorId = String(value.userId ?? value.id ?? '');
      return { factoryId: String(value.factoryUser?.factoryId || value.factoryId || ''), actorId,
        matchesExpectedUsername: String(value.username || value.factoryUser?.username || '') === expected.username,
        matchesExpectedActorId: !expected.actorId || actorId === String(expected.actorId) };
      }, { username: expectedUsername, actorId: options.expectedActorId || null });
    } catch {
      const failure = createScenarioResult('actor-proof-read', page.url());
      failure.result = 'TOOL_ERROR';
      failure.rootCauseClass = 'tool';
      failure.pageEvidence.push({ reason: 'Authenticated actor identity could not be read' });
      results.push(assertScenarioResult(failure));
    }
    report.actorProof = actorProof;
    report.exitCode = reportExitCode(report);
    const safeReport = sanitizeValue(report);
    const files = await writeEvidence(safeReport, evidenceDir, { productionReadonly: true, page });
    return { ...safeReport, evidence: files };
  } finally {
    scenarioRef.value = 'teardown';
    network.dispose();
    consoleRecorder.dispose();
    await mutationGuard.dispose();
  }
}

module.exports = { SCENARIOS, describeHarness, resolveScenarios, reportExitCode, runSuiteWithPage };
