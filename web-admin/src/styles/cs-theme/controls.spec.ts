import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import postcss from 'postcss';
import { expect, it } from 'vitest';

it('gives text buttons primary ink instead of inheriting solid white text', () => {
  const css = postcss.parse(readFileSync(resolve(__dirname, 'controls.css'), 'utf8'));
  let textColor: string | undefined;
  css.walkRules('html:root .el-button.is-text:not(.is-link):not(.is-plain)', (rule) => {
    rule.walkDecls('--el-button-text-color', ({ value }) => {
      textColor = value;
    });
  });

  expect(textColor).toBe('var(--cs-primary)');
});
