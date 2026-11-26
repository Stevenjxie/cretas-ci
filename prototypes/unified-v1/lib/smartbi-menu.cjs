'use strict';
const nav = require('../src/smartbi/navigation.json');

const entries = new Set(nav.entries.map(x => x.path));
const tools = new Set(nav.tools.map(x => x.path));
const production = new Set([...nav.production, ...nav.cost].map(x => x.id));
const nativePaths = new Set([
  ...nav.production.map(x => x.native), ...nav.cost.map(x => x.native),
  ...nav.business.map(x => x.native), ...tools,
  '/smart-bi/dashboard', '/analytics/overview', '/analytics/indicators',
  '/analytics/supply-chain', '/warehouse/material-price-trend', '/smart-bi/analysis'
].map(x => x.split('?')[0]));

function redirect(u) {
  const p = u.pathname.replace(/\/$/, '') || '/';
  const report = p.match(/^\/analytics\/ai-reports\/([^/]+)$/);
  let target = report ? nav.redirects['/analytics/ai-reports'] : nav.redirects[p];
  if (p === '/analytics/overview' && u.searchParams.get('view') === 'product-cost') {
    target = nav.redirects['/lsm/cost'];
  }
  if (p === '/production/analysis-query') {
    const tab = u.searchParams.get('tab');
    if (production.has(tab)) target = '/smart-bi/production-cost?tab=' + tab;
    if (tab === 'workshop-report') target = nav.redirects['/analytics/production-report'];
    if (tab === 'yield-cost') target = nav.redirects['/production-analytics/yield-cost'];
  }
  if (p === '/smart-bi/analysis-hub' && (u.searchParams.get('tab') === 'indicator' ||
      (u.searchParams.get('tab') === 'kpi' && u.searchParams.has('sub')))) {
    target = nav.redirects['/indicator-center'];
  }
  if (p === '/smart-bi/analysis-hub' && u.searchParams.get('tab') === 'factory') {
    target = '/smart-bi/analysis-hub?tab=kpi&section=factory';
  }
  if (p === '/quality/inspections') {
    const forAnalysis = u.searchParams.get('tab') === 'analysis';
    const forRecords = u.searchParams.get('view') === 'records' ||
      ['stage', 'no', 'id', 'ref'].some(key => u.searchParams.has(key));
    if (forAnalysis || !forRecords) target = '/smart-bi/production-cost?tab=quality';
  }
  if (!target && p !== u.pathname && (entries.has(p) || tools.has(p))) target = p;
  if (!target) return null;
  const destination = new URL(target, u.origin);
  const query = new URLSearchParams(u.search);
  if (p === '/analytics/overview' && query.get('view') === 'product-cost') query.delete('view');
  for (const [key, value] of destination.searchParams) query.set(key, value);
  if (destination.pathname === '/smart-bi/analysis-hub' && query.get('tab') === 'kpi') query.delete('sub');
  if (report) query.set('reportId', new URLSearchParams('id=' + report[1].replace(/\+/g, '%2B')).get('id'));
  return destination.pathname + (query.size ? '?' + query : '') + u.hash;
}

function isPage(path) { return entries.has(path) || tools.has(path); }
function isLegacy(path) {
  return Object.hasOwn(nav.redirects, path) || /^\/analytics\/ai-reports\/[^/]+$/.test(path);
}

module.exports = { nav, redirect, isPage, isLegacy, nativePaths };
