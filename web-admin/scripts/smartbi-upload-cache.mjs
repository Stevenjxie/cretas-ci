// Run from web-admin with node scripts/smartbi-upload-cache.mjs. All APIs are intercepted.
import assert from 'node:assert/strict'
import { chromium } from '@playwright/test'
import { createServer } from 'vite'

const user={id:1,username:'offline',userType:'factory',factoryUser:{factoryId:'F_TEST',factoryType:'FACTORY',role:'factory_super_admin'}}
const entry=`
import {createApp} from 'vue'
import {createPinia} from 'pinia'
import {createRouter, createWebHistory} from 'vue-router'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import {useAuthStore} from '@/store/modules/auth'
import {usePermissionStore} from '@/store/modules/permission'
import {i18n} from '@/i18n'
import Analysis from '@/views/smart-bi/SmartBIAnalysis.vue'
import Upload from '@/views/smart-bi/ExcelUpload.vue'
const app=createApp(location.pathname.endsWith('upload') ? Upload : Analysis)
const router=createRouter({history:createWebHistory(),routes:[{path:'/smart-bi/upload',component:Upload},{path:'/smart-bi/analysis',component:Analysis}]})
app.use(createPinia()).use(ElementPlus).use(i18n)
useAuthStore().user=${JSON.stringify(user)}
localStorage.setItem('cretas_user', JSON.stringify(useAuthStore().user))
usePermissionStore().canWrite=()=>true
app.use(router)
router.isReady().then(()=>app.mount('#app'))
`

const detail = Array.from({ length: 30 }, (_, i) => ({
  日期: '2026-11-' + String(i + 1).padStart(2, '0'), 类别: '乙丙甲'[i % 3], 销售额: 107 + 7 * i, 数量: i + 2,
}))
const months = Array.from({ length: 12 }, (_, i) => (i + 1) + '月')
const monthly = [{ 科目: '销售额', ...Object.fromEntries(months.map((m, i) => [m, i + 11])), 合计: 198 }]
const notes = Array.from('甲乙丙丁戊己', 名称 => ({ 名称, 备注: '虚构样本' }))
const notice = '这组数据不适合画图，请查看原始表格。'
const insight = '样本共三十行，销售额逐日增加。'
const scenarios = [
  ['analysis-detail', 'analysis', detail],
  ['analysis-month', 'analysis', monthly],
  ['import-detail', 'upload', detail],
  ['import-text', 'upload', notes],
  ['history-text', 'analysis', notes],
  ['history-full', 'analysis', detail],
]


async function run(page, name, view, rows) {
  const calls = []
  const history = name.startsWith('history')
  const full = name === 'history-full'
  const headers = Object.keys(rows[0])
  const values = rows === monthly ? months.map(m => rows[0][m]) : rows.map(r => r.销售额)
  const option = {
    xAxis: { type: 'category', data: rows === monthly ? months : rows.map(r => r.日期) },
    yAxis: { type: 'value' }, series: [{ type: 'line', data: values }],
  }
  const chart = { chartType: 'line', title: '销售额', config: option }
  const id = 73
  const count = rows.length
  const fileName = name + '.csv'
  const base = server.resolvedUrls.local[0]
  await page.route('**/*', async route => {
    const req = route.request()
    const url = new URL(req.url())
    const path = url.pathname
    if (url.origin !== new URL(base).origin) return route.abort()
    if (path.startsWith('/smart-bi/')) return route.fulfill({
      contentType: 'text/html',
      body: '<!doctype html><meta charset="utf-8"><style>body{font-family:Microsoft YaHei;margin:20px;background:#f5f7fa}</style><div id="app"></div><script type="module" src="/qa.js"></script>',
    })
    if (!/^\/(api|smartbi-api)\//.test(path)) return route.continue()
    calls.push(path.includes('/analysis-cache/') ? 'cache-' + req.method() : path.split('/').pop())
    let json = { success: true, data: null }
    if (path.endsWith('/uploads')) json.data = [{
      id: history ? id : 72, fileName: history ? fileName : 'previous.csv',
      sheetName: 'Sheet', rowCount: count, status: 'COMPLETED', createdAt: '2026-12-12T08:00:00Z',
    }]
    if (path.endsWith('/analysis-cache/72')) return route.fulfill({
      json: { success: true, cached: true, _partial: false, charts: [chart], aiAnalysis: insight },
    })
    if (path.endsWith('/sheets')) json.data = [{ index: 0, name: 'Sheet', rowCount: count+1, columnCount: headers.length, empty: false, previewHeaders: headers }]
    if (path.endsWith('/upload-batch-stream')) {
      const sheet = {
        sheetIndex: 0, sheetName: 'Sheet', success: true, savedRows: count, uploadId: id, tableType: 'data',
        flowResult: {
          success: true, recommendedChartType: 'LINE_BAR',
          chartConfig: { chartType: 'BAR', templateCode: 'turnover_comparison', data: { sales_amount: { '2026-11-01': 107 } } },
          aiAnalysis: 'AI 分析生成失败: Python LLM chat 失败: HTTP 500',
        },
      }
      const result = { totalSheets: 1, successCount: 1, failedCount: 0, totalSavedRows: count, results: [sheet] }
      return route.fulfill({ contentType: 'text/event-stream', body: 'event:complete\ndata:' +
        JSON.stringify({ type: 'COMPLETE', progress: 100, result }) + '\n\n' })
    }
    if (path.endsWith('/upload-and-analyze')) json.data = {
      success: true, uploadId: id, requiresConfirmation: true, detectedDataType: rows === notes ? 'UNKNOWN' : 'SALES',
      parseResult: { success: true, rowCount: count, headers, previewData: rows },
    }
    if (path.endsWith('/data')) json.data = { data: rows, headers, total: count }
    if (path.endsWith('/fields')) json.data = []
    if (path.includes('/analysis-cache/') && req.method() === 'GET') json = {
      success: true, cached: true, _partial: !full, kpiSummary: { columns: [], rowCount: count, columnCount: headers.length },
      charts: full ? [chart] : null, chartConfig: null, aiAnalysis: full ? insight : null,
    }
    if (path.endsWith('/smart-recommend')) {
      const text = rows === notes
      json = { success: true, message: text ? notice : null, data: {
        method: text ? 'no_chart' : 'fallback',
        recommendations: text ? [] : [{ chartType: 'line', source: 'fallback', xField: headers[0], yFields: [headers[1] === '类别' ? '销售额' : headers[1]], priority: 1 }],
        dataInfo: { rowCount: count, numericColumns: text ? [] : rows === monthly ? months : ['销售额','数量'],
          categoricalColumns: text ? headers : [headers[0]], dateColumns: [] },
      }}
    }
    if (path.endsWith('/quick-summary')) json = { success: true, columns: [], rowCount: count, columnCount: headers.length }
    if (path.endsWith('/batch')) json.data = { charts: [{ success: true, ...chart }] }
    if (path.endsWith('/generate-stream')) return route.fulfill({
      contentType: 'text/event-stream', body: 'event: done\ndata: ' + JSON.stringify({
        success: true, insights: rows === notes ? [] : [{ type: 'trend', text: insight }],
      }) + '\n\n',
    })
    return route.fulfill({ json })
  })
  try {
    await page.goto(base + 'smart-bi/' + view + '?tab=analysis', { timeout: 60000 })
    if (!history) {
      if (view === 'analysis') {
        await page.locator('.result-section canvas').first().waitFor()
        await page.getByText('上传新文件', { exact: true }).click()
        calls.length = 0
      }
      await page.locator('input[type=file]').first().setInputFiles({
        name: fileName, mimeType: 'text/csv', buffer: Buffer.from([headers, ...rows.map(Object.values)].join('\n')),
      })
      if (view === 'upload') {
        await page.getByText('全部确认', { exact: true }).click()
        await page.getByText('查看分析结果', { exact: true }).click()
      } else await page.getByText('开始分析', { exact: true }).click()
    }
    const result = page.locator(view === 'upload' ? '.analysis-result' : '.result-section').first()
    await result.waitFor()
    if (rows === notes) {
      await result.getByText(notice, { exact: true }).first().waitFor({ timeout: 5000 })
      assert.equal(await result.locator('canvas').count(), 0)
      assert(!calls.includes('batch'))
    } else {
      const canvas = result.locator('canvas').first()
      await canvas.waitFor({ timeout: 5000 })
      const box = await canvas.boundingBox()
      assert(box.width > 0 && box.height > 0)
      if (view === 'upload') await result.getByText(insight, { exact: false }).first().waitFor()
    }
    assert(calls.includes('cache-GET'))
    assert.equal(calls.includes('smart-recommend'), !full)
    if (process.env.SHOTS) {
      await page.waitForTimeout(1300)
      await page.screenshot({ path: process.env.SHOTS + '/' + name + '.png', fullPage: true })
    }
  } finally {
    console.log(name, calls.join(' '))
    await page.close()
  }
}


const server = await createServer({
  plugins: [{
    name: 'smartbi-cache-test',
    resolveId(id) { if (id === '/qa.js') return process.cwd() + '/qa.js' },
    load(id) { if (id.endsWith('/qa.js')) return entry },
  }],
  server: { host: '127.0.0.1', port: 5196, hmr: false },
  logLevel: 'error',
})
let browser
let failures = 0
try {
  await server.listen()
  browser = await chromium.launch({ headless: false, channel: 'chrome' })
  for (const scenario of scenarios) {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, locale: 'zh-CN' })
    page.setDefaultTimeout(20000)
    try {
      await run(page, ...scenario)
      console.log('PASS', scenario[0])
    } catch (error) {
      console.error('FAIL', scenario[0], error.message)
      failures++
    }
  }
  console.log(scenarios.length - failures, 'passed', failures, 'failed')
  if (failures) process.exitCode = 1
} finally {
  await browser?.close()
  await server.close()
}
