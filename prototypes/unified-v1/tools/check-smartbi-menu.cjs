'use strict';
const assert = require('node:assert/strict');
const { nav, redirect, isPage } = require('../lib/smartbi-menu.cjs');
const origin = 'http://127.0.0.1:19063';
const go = path => redirect(new URL(path, origin));

assert.deepEqual(nav.entries.map(x => x.label), ['总览', '生产与成本', '进销存与物料', '经营分析', '数据问答', '数据管理']);
assert.deepEqual([nav.production.length, nav.cost.length, nav.business.length, nav.tools.length], [5, 3, 4, 6]);
assert.equal(nav.entries.filter(x => x.path === '/smart-bi/analysis').length, 1);
assert.equal(nav.tools.filter(x => x.trial).length, 4);
assert.equal(nav.business.filter(x => x.id === 'kpi').length, 1);
for (const [from, to] of Object.entries(nav.redirects)) {
  const actual = new URL(go(from + '?acceptanceSession=test-smartbi-1126#deep-link'), origin);
  const expected = new URL(to, origin);
  assert.equal(actual.pathname, expected.pathname, from);
  for (const [key, value] of expected.searchParams) assert.equal(actual.searchParams.get(key), value, from);
  assert.equal(actual.searchParams.get('acceptanceSession'), 'test-smartbi-1126', from);
  assert.equal(actual.hash, '#deep-link', from);
  assert.equal(go(actual.href), null, from + ' must stop after one redirect');
}
for (const { path } of [...nav.entries, ...nav.tools]) {
  assert.ok(isPage(path), path);
  assert.equal(go(path), null, path);
}
assert.equal(go('/analytics/overview?view=product-cost&order=123'), '/smart-bi/production-cost?order=123&tab=cost-summary');
assert.equal(go('/production/analysis-query?tab=process-io&product=P-1'), '/smart-bi/production-cost?tab=process-io&product=P-1');
assert.equal(go('/production/analysis-query?tab=workshop-report'), '/smart-bi/production-cost?tab=data-analysis&section=workshop-report');
assert.equal(go('/analytics/ai-reports/RP%2B9'), '/smart-bi/overview?focus=report&reportId=RP%2B9');
assert.equal(go('/smart-bi/analysis-hub?tab=factory'), '/smart-bi/analysis-hub?tab=kpi&section=factory');
assert.equal(go('/smart-bi/analysis-hub?tab=indicator&sub=old'), '/smart-bi/analysis-hub?tab=kpi');
assert.equal(go('/quality/inspections?tab=analysis'), '/smart-bi/production-cost?tab=quality');
assert.equal(go('/quality/inspections'), '/smart-bi/production-cost?tab=quality');
assert.equal(go('/quality/inspections?view=records'), null);
assert.equal(go('/quality/inspections?no=QC-001'), null);
assert.equal(go('/smart-bi/query?q=%E4%BA%A7%E9%87%8F'), '/smart-bi/analysis?q=%E4%BA%A7%E9%87%8F&tab=query');

console.log('SmartBI menu: 6 entries, 12 analysis tabs, 6 tools, ' + Object.keys(nav.redirects).length + ' path aliases verified');
