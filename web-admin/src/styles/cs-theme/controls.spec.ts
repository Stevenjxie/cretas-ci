import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import postcss from 'postcss';
import { expect, it } from 'vitest';

it.each([
  ['--el-button-text-color', 'var(--cs-primary)'],
  ['--el-button-hover-text-color', 'var(--cs-primary-hover)'],
  ['--el-button-active-text-color', 'var(--cs-primary)'],
  ['--el-button-disabled-text-color', 'var(--cs-primary)'],
])('gives text buttons readable ink through %s', (property, expected) => {
  const css = postcss.parse(readFileSync(resolve(__dirname, 'controls.css'), 'utf8'));
  let textColor: string | undefined;
  css.walkRules('html:root .el-button.is-text:not(.is-link):not(.is-plain)', (rule) => {
    rule.walkDecls(property, ({ value }) => {
      textColor = value;
    });
  });

  expect(textColor).toBe(expected);
});
