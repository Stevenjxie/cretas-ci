'use strict';

/**
 * Which gitignored environment variables hold the CLI login for each tenant.
 *
 * A dedicated-tenant entry never falls back to the generic E2E_USERNAME pair:
 * that pair is the F006 administrator, and a silent fallback would start a
 * run for one tenant with another tenant's account. The live login response
 * still has to prove the tenant afterwards (core/ui-login.js).
 */
const DEDICATED_ADMIN_ENV = Object.freeze({
  LIUSHANMEN: Object.freeze({ user: 'TEST_LIUSHANMEN_ADMIN_USER', pass: 'TEST_LIUSHANMEN_ADMIN_PASS' }),
  FOOD_0000_001: Object.freeze({ user: 'TEST_WEIMEI_ADMIN_USER', pass: 'TEST_WEIMEI_ADMIN_PASS' }),
});

function resolveCliCredentials(expectedFactoryId, env) {
  const dedicated = Object.hasOwn(DEDICATED_ADMIN_ENV, expectedFactoryId) ? DEDICATED_ADMIN_ENV[expectedFactoryId] : null;
  const userVariable = dedicated ? dedicated.user : 'E2E_USERNAME';
  const passVariable = dedicated ? dedicated.pass : 'E2E_PASSWORD';
  const username = env[userVariable];
  const password = env[passVariable];
  if (!username || !password) {
    throw new Error(`${userVariable} and ${passVariable} are required from a gitignored environment source`);
  }
  return {
    username,
    password,
    expectedUsername: dedicated ? username : env.E2E_EXPECTED_USERNAME || 'f006_admin',
  };
}

module.exports = { DEDICATED_ADMIN_ENV, resolveCliCredentials };
