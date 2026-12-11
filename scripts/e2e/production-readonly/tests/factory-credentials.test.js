'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { DEDICATED_ADMIN_ENV, resolveCliCredentials } = require('../config/factory-credentials');
const { FACTORY_ANALYSIS_FACTORY_IDS } = require('../config/factory-analysis-scope');
const { parseQuestionFile } = require('../scenarios/factory-analysis-question-set-readonly');

const env = Object.freeze({
  E2E_USERNAME: 'fixture_f006', E2E_PASSWORD: 'fixture-f006-pass',
  TEST_LIUSHANMEN_ADMIN_USER: 'fixture_lsm', TEST_LIUSHANMEN_ADMIN_PASS: 'fixture-lsm-pass',
  TEST_WEIMEI_ADMIN_USER: 'fixture_weimei', TEST_WEIMEI_ADMIN_PASS: 'fixture-weimei-pass',
});

test('each admitted tenant logs in with its own account and expects that same account', () => {
  assert.deepEqual(resolveCliCredentials('FOOD_0000_001', env),
    { username: 'fixture_weimei', password: 'fixture-weimei-pass', expectedUsername: 'fixture_weimei' });
  assert.deepEqual(resolveCliCredentials('LIUSHANMEN', env),
    { username: 'fixture_lsm', password: 'fixture-lsm-pass', expectedUsername: 'fixture_lsm' });
  assert.deepEqual(resolveCliCredentials('F006', env),
    { username: 'fixture_f006', password: 'fixture-f006-pass', expectedUsername: 'f006_admin' });
  assert.equal(resolveCliCredentials('F006', { ...env, E2E_EXPECTED_USERNAME: 'fixture_named' }).expectedUsername, 'fixture_named');
});

test('a dedicated tenant never falls back to the generic F006 pair', () => {
  const genericOnly = { E2E_USERNAME: 'fixture_f006', E2E_PASSWORD: 'fixture-f006-pass', E2E_EXPECTED_USERNAME: 'f006_admin' };
  assert.throws(() => resolveCliCredentials('FOOD_0000_001', genericOnly),
    /TEST_WEIMEI_ADMIN_USER and TEST_WEIMEI_ADMIN_PASS are required/u);
  assert.throws(() => resolveCliCredentials('LIUSHANMEN', genericOnly),
    /TEST_LIUSHANMEN_ADMIN_USER and TEST_LIUSHANMEN_ADMIN_PASS are required/u);
  assert.throws(() => resolveCliCredentials('FOOD_0000_001', { ...genericOnly, TEST_WEIMEI_ADMIN_USER: 'fixture_weimei' }),
    /TEST_WEIMEI_ADMIN_PASS/u);
  assert.throws(() => resolveCliCredentials('F006', {}), /E2E_USERNAME and E2E_PASSWORD are required/u);
  // Inherited object keys are not tenants.
  assert.throws(() => resolveCliCredentials('constructor', {}), /E2E_USERNAME and E2E_PASSWORD are required/u);
});

test('error text names variables only, never their values', () => {
  try {
    resolveCliCredentials('FOOD_0000_001', { TEST_WEIMEI_ADMIN_USER: 'fixture_weimei_secret_name' });
    assert.fail('expected a missing-credential error');
  } catch (error) {
    assert.doesNotMatch(error.message, /fixture_weimei_secret_name/u);
  }
});

test('every dedicated login belongs to an admitted analysis tenant and the CLI uses the resolver', () => {
  for (const factoryId of Object.keys(DEDICATED_ADMIN_ENV)) assert.ok(FACTORY_ANALYSIS_FACTORY_IDS.includes(factoryId), factoryId);
  const cli = readFileSync(path.join(__dirname, '..', 'cli-runner.mjs'), 'utf8');
  assert.match(cli, /resolveCliCredentials\(expectedFactoryId, process\.env\)/u);
  assert.doesNotMatch(cli, /process\.env\.(?:E2E_USERNAME|E2E_PASSWORD|TEST_[A-Z_]+_(?:USER|PASS))\b/u);
});

test('the FOOD_0000_001 read-only question file parses under the shared question-set limits', () => {
  const file = path.resolve(__dirname, '../../../../docs/smartbi/weimei/readonly-questions.json');
  const questions = parseQuestionFile(readFileSync(file, 'utf8'));
  assert.deepEqual(questions, ['10月有哪些计划外生产？', '10月计划与实际差多少？', '10月客诉率是多少？']);
});
