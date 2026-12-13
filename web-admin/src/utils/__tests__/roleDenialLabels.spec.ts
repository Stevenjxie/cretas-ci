import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, it } from 'vitest';

// The API also serves non-Web clients. Keep its bundled role labels in sync with ROLE_LABELS.
it.each(['zh-CN', 'en-US', 'it-IT'])('uses the Web role names in %s access denials', locale => {
  const common: Record<string, string> = JSON.parse(
    readFileSync(resolve('src/locales', locale, 'common.json'), 'utf8'),
  );
  const errors = readFileSync(resolve(
    '../backend/java/cretas-api/src/main/resources/i18n/errors', `errors_${locale}.properties`,
  ), 'utf8').split(/\r?\n/);
  const roles = Object.entries(common).filter(([key]) => key.startsWith('common.enum_display.role_labels.'));
  expect(roles.length).toBeGreaterThan(0);
  for (const [key, label] of roles) {
    const role = key.slice(key.lastIndexOf('.') + 1, key.lastIndexOf('_'));
    expect(errors.includes(`guard.roleLabel.${role}=${label}`), role).toBe(true);
  }
});
