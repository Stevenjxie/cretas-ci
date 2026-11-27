'use strict';

const { runReadOnlyPageScenario } = require('./_shared');
const { isSafeEvidenceDirectory } = require('../core/evidence-writer');

const id = 'operating-report-export-readonly';
const narrativeHeading = '经营解读与建议';

function validateFactory(factoryId) {
  if (factoryId !== 'F006') throw new Error(`${id} requires the F006 demo factory`);
}

function validateReportId(reportId) {
  if (!/^[1-9]\d*$/.test(String(reportId)) || !Number.isSafeInteger(Number(reportId))) {
    throw new Error(`${id} requires an existing positive integer report ID`);
  }
}

async function saveExport(page, dialog, evidenceDir, reportId, format, buttonName, mime) {
  const [response, download] = await Promise.all([
    page.waitForResponse((response) => {
      const url = new URL(response.url());
      return url.origin === new URL(page.url()).origin
        && url.pathname === `/api/mobile/F006/ai/reports/${reportId}/export`
        && url.searchParams.get('format') === format && response.request().method() === 'GET';
    }, { timeout: 20_000 }).then((response) => {
      if (response.status() !== 200 || response.headers()['content-type']?.split(';')[0] !== mime) {
        throw new Error(`${format} export returned HTTP ${response.status()} or an unexpected media type`);
      }
      return response;
    }),
    page.waitForEvent('download', { timeout: 20_000 }),
    dialog.getByRole('button', { name: buttonName, exact: true }).click({ timeout: 10_000 }),
  ]);
  if (!download.suggestedFilename().endsWith(`.${format}`)) throw new Error(`Wrong download extension for ${format}`);
  await download.saveAs(`${evidenceDir}/report-${reportId}.${format}`);
  return response.status();
}

module.exports = {
  id, defaultEnabled: false, validateFactory,
  run(ctx) {
    const { operatingReportId: reportId, evidenceDir } = ctx;
    validateReportId(reportId);
    if (!isSafeEvidenceDirectory(evidenceDir)) throw new Error('Report downloads require a gitignored evidence directory');
    return runReadOnlyPageScenario(ctx, {
      id,
      path: `/analytics/ai-reports/${reportId}`,
      async inspect(page) {
        const dialog = page.getByRole('dialog');
        const body = dialog.getByTestId('report-body');
        await body.getByRole('heading', { name: narrativeHeading, exact: true }).waitFor({ timeout: 15_000 });
        const measures = await body.evaluate(async (element) => {
          const values = Array.from(element.querySelectorAll('li')).flatMap((item) =>
            item.innerText.normalize('NFKC').match(/[0-9]+(?:[.,][0-9]+)*\s*(?:元|%|单)/gu) || []);
          const input = new TextEncoder().encode(values.map(value => value.replace(/\s+/gu, '')).join('\n'));
          const digest = await crypto.subtle.digest('SHA-256', input);
          const sha256 = Array.from(new Uint8Array(digest), value => value.toString(16).padStart(2, '0')).join('');
          return { count: values.length, sha256 };
        });
        if (!measures.count) throw new Error('No numeric business measures in the report body');

        const [markdown] = await Promise.all([
          page.waitForEvent('download', { timeout: 15_000 }),
          dialog.getByRole('button', { name: '下载文本（.md）', exact: true }).click({ timeout: 10_000 }),
        ]);
        if (!markdown.suggestedFilename().endsWith('.md')) throw new Error('Wrong download extension for the report body');
        await markdown.saveAs(`${evidenceDir}/report-${reportId}.md`);

        const pdfStatus = await saveExport(page, dialog, evidenceDir, reportId, 'pdf', '导出 PDF', 'application/pdf');
        const pptxStatus = await saveExport(page, dialog, evidenceDir, reportId, 'pptx', '导出 PPT', 'application/vnd.openxmlformats-officedocument.presentationml.presentation');
        return { reportId: Number(reportId), pdfStatus, pptxStatus, measures, reportGraphics: await body.locator('img, canvas, svg').count() };
      },
      screenshot: true,
    });
  },
};
