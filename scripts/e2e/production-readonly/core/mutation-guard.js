'use strict';

const { findAuthRequest, findReadonlyPost, READONLY_POST_WHITELIST } = require('../config/readonly-post-whitelist');
const { sanitizeUrl, summarizePayload } = require('./sanitizer');

const MUTATING_METHODS = new Set(['POST', 'PUT', 'PATCH', 'DELETE']);
// B019: web-admin batches page-view telemetry to POST /api/mobile/{factoryId}/activity-events.
// That endpoint inserts rows, so a read-only run must not send it; but it is not a business
// mutation either, so it is aborted before send and counted separately instead of failing the run.
const ACTIVITY_EVENTS_PATH = /^\/api\/mobile\/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}\/activity-events$/;
const ACTIVITY_EVENT_KEYS = new Set(['eventId', 'source', 'action', 'route', 'detail', 'occurredAt']);

function pathnameOf(url) {
  try { return new URL(url).pathname; } catch { return ''; }
}

function isActivityTelemetry(method, url, body) {
  if (method !== 'POST' || !ACTIVITY_EVENTS_PATH.test(pathnameOf(url))) return false;
  if (!body || typeof body !== 'object' || Array.isArray(body)) return false;
  if (Object.keys(body).length !== 1 || !Array.isArray(body.events) || body.events.length === 0) return false;
  return body.events.every((event) => event && typeof event === 'object' && !Array.isArray(event)
    && Object.keys(event).every((key) => ACTIVITY_EVENT_KEYS.has(key)));
}

function classifyMutation(method, url, whitelist = READONLY_POST_WHITELIST, body = null) {
  const upper = String(method || '').toUpperCase();
  if (!MUTATING_METHODS.has(upper)) return { kind: 'safe-method' };
  const auth = findAuthRequest(upper, url);
  if (auth) return { kind: 'auth', entry: auth };
  const readonly = findReadonlyPost(upper, url, whitelist, body);
  if (readonly) return { kind: 'readonly-post', entry: readonly };
  if (isActivityTelemetry(upper, url, body)) return { kind: 'telemetry' };
  return { kind: 'business-mutation' };
}

async function installMutationGuard(context, options = {}) {
  const scenarioRef = options.scenarioRef || { value: 'bootstrap' };
  const whitelist = options.readonlyPostWhitelist || READONLY_POST_WHITELIST;
  const authRequests = [];
  const readonlyPostRequests = [];
  const blockedMutationAttempts = [];
  const actualBusinessWriteRequests = [];
  const suppressedTelemetryRequests = [];
  const allowedByRequest = new WeakMap();

  const handler = async (route) => {
    const request = route.request();
    const method = request.method().toUpperCase();
    let requestBody = null;
    if (MUTATING_METHODS.has(method)) {
      try {
        requestBody = request.postDataJSON();
      } catch {
        requestBody = null;
      }
    }
    const classification = classifyMutation(method, request.url(), whitelist, requestBody);
    if (classification.kind === 'safe-method') {
      await route.continue();
      return;
    }

    const record = {
      method,
      url: sanitizeUrl(request.url()),
      scenario: scenarioRef.value || 'unknown',
      at: new Date().toISOString(),
    };
    const allowed = options.allowMutationShape?.(classification, method, request.url(), requestBody) !== false;
    if (classification.kind === 'auth' && allowed) {
      authRequests.push({ ...record, classificationId: classification.entry.id });
      allowedByRequest.set(request, classification.kind);
      await route.continue();
      return;
    }
    if (classification.kind === 'readonly-post' && allowed) {
      readonlyPostRequests.push({ ...record, classificationId: classification.entry.id });
      allowedByRequest.set(request, classification.kind);
      await route.continue();
      return;
    }

    if (classification.kind === 'telemetry') {
      suppressedTelemetryRequests.push({ ...record, events: requestBody.events.length, blockedBeforeSend: true });
      allowedByRequest.set(request, classification.kind);
      await route.abort('blockedbyclient');
      return;
    }

    blockedMutationAttempts.push({
      ...record,
      requestPayload: summarizePayload(requestBody),
      safetyStatus: 'FAIL',
      blockedBeforeSend: true,
    });
    await route.abort('blockedbyclient');
  };

  const responseListener = (response) => {
    const request = response.request();
    const method = request.method().toUpperCase();
    if (!MUTATING_METHODS.has(method)) return;
    const classification = classifyMutation(method, request.url(), whitelist);
    if (classification.kind === 'business-mutation' && !allowedByRequest.has(request)) {
      actualBusinessWriteRequests.push({
        method,
        url: sanitizeUrl(request.url()),
        status: response.status(),
        scenario: scenarioRef.value || 'unknown',
        at: new Date().toISOString(),
      });
    }
  };

  await context.route('**/*', handler);
  context.on('response', responseListener);

  return {
    authRequests,
    readonlyPostRequests,
    blockedMutationAttempts,
    actualBusinessWriteRequests,
    suppressedTelemetryRequests,
    recordBlockedConfirmation(url, confirmationType) {
      blockedMutationAttempts.push({
        method: 'UI', url: sanitizeUrl(url), scenario: scenarioRef.value || 'unknown',
        at: new Date().toISOString(), confirmationType, safetyStatus: 'FAIL', blockedBeforeSend: true,
      });
    },
    get actualBusinessWrites() {
      return actualBusinessWriteRequests.length;
    },
    snapshot() {
      return {
        authRequests: authRequests.slice(),
        readonlyPostRequests: readonlyPostRequests.slice(),
        blockedMutationAttempts: blockedMutationAttempts.slice(),
        actualBusinessWriteRequests: actualBusinessWriteRequests.slice(),
        actualBusinessWrites: actualBusinessWriteRequests.length,
        suppressedTelemetryRequests: suppressedTelemetryRequests.slice(),
      };
    },
    async dispose() {
      context.off('response', responseListener);
      await context.unroute('**/*', handler);
    },
  };
}

module.exports = { MUTATING_METHODS, classifyMutation, installMutationGuard, isActivityTelemetry };
