import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { sourceWithChinese } from '@/i18n-pilot/sourceForTests';
import { useT } from '@/i18n-pilot/useT';

const source = (path: string): string =>
  readFileSync(resolve(process.cwd(), path), 'utf8');

describe('label QC training lifecycle UI contract', () => {
  const page = sourceWithChinese(source('src/views/quality/label-qc/index.vue'));
  const api = source('src/api/labelQc.ts');
  // Compare shortcut bindings and their translated text for both static and reactive labels.
  const workbench = sourceWithChinese(source('src/views/quality/label-qc/LabelQcReviewWorkbench.vue'))
    .replace(/get text\(\) \{ return ('[^']+'); \}/g, 'text: $1');

  it('separates daily review, reviewed-data management, and archives', () => {
    expect(page).toContain('待人工审核');
    expect(page).toContain('已审核整理');
    expect(page).toContain('归档记录');
    expect(page).toContain('归档不删除，可随时恢复');
    expect(api).toContain('/archive');
    expect(api).toContain('/restore');
  });

  it('keeps backup export separate from approved training export', () => {
    expect(page).toContain('下载照片备份');
    expect(page).toContain('createPhotoArchive');
    expect(page.indexOf('const archive = await createPhotoArchive'))
      .toBeLessThan(page.indexOf('const recordResponse = await backupLabelQcTask'));
    expect(page).toContain('导出已批准训练集');
    expect(api).toContain('/backup');
    expect(api).toContain('/training-export');
  });

  it('supports reviewed-task selection and builds one complete bulk archive before audit writes', () => {
    expect(page).toContain('type="selection"');
    expect(page).toContain(':selectable="canSelectForPhotoBackup"');
    expect(page).toContain('批量下载照片');
    expect(page).toContain('createBulkPhotoArchive');
    expect(page.indexOf('const archive = await createBulkPhotoArchive(details);'))
      .toBeLessThan(page.indexOf('const recordResults = await Promise.allSettled'));
    expect(page.indexOf('const recordResults = await Promise.allSettled'))
      .toBeLessThan(page.indexOf('downloadPhotoArchive(archive);', page.indexOf('async function backupSelectedTasks')));
  });

  it('narrows the queue by production date and allows big pages before exporting', () => {
    expect(page).toContain('生产日期起');
    expect(page).toContain('生产日期止');
    expect(page).toContain('productionDateFrom: productionDateRange.value?.[0]');
    expect(page).toContain('productionDateTo: productionDateRange.value?.[1]');
    expect(page).toContain('const PAGE_SIZES = [20, 50, 100, 200, 500];');
    expect(page).toContain(':page-sizes="PAGE_SIZES"');
    expect(page).toContain('@size-change="changePageSize"');
    expect(api).toContain('productionDateFrom');
    expect(api).toContain('productionDateTo');
  });

  it('gates explicit training approval behind the system permission', () => {
    expect(page).toContain("permissions.includes('system:read_write')");
    expect(page).toContain('批准训练');
    expect(page).toContain('拒绝训练');
    expect(page).toContain('此操作不会自动训练或发布模型');
    expect(api).toContain('/training-decision');
  });

  it('keeps the customer risk queue separate from platform training truth', () => {
    expect(api).toContain("| 'AUTO_PASSED'");
    expect(page).toContain("? ['NEEDS_REVIEW', 'ANALYSIS_FAILED']");
    expect(page).toContain(": ['AUTO_PASSED', 'REVIEWED']");
    expect(page).toContain('客户只处理 AI 风险与无法判断照片');
    expect(page).toContain("row.status === 'AUTO_PASSED'");
    expect(page).toContain('非人工真值');
    expect(page).toContain("return task.status === 'REVIEWED'");
    expect(page).toContain("<template v-if=\"row.status === 'REVIEWED'\">");
  });

  it('keeps only suspicious boxes actionable without tray outlines, guide rows, or brush tools', () => {
    expect(workbench).toContain('v-for="item in visibleItems"');
    expect(workbench).toContain('托盘无需描框');
    expect(workbench).not.toContain('horizontal-guide');
    expect(workbench).not.toContain('buildHorizontalGuideRows');
    expect(workbench).not.toContain('object-tray-box');
    expect(workbench).not.toContain('reference-box');
    expect(workbench).not.toContain("mode: 'brush'");
    expect(workbench).not.toContain('漏了盒子');
    expect(workbench).not.toContain('删错盒子');
    expect(workbench).toContain("showTechnicalObjectReview.value || selectedObject.value?.decision === 'ADDED'");
    expect(workbench).toContain('if (!displayedObjectDraft.value.trays.length) break;');
  });

  it('shows normal label boxes and problem boxes together without requiring optional correction mode', () => {
    expect(workbench).toContain('activeDraft.value?.items.filter((item) => Boolean(item.bbox))');
    expect(workbench).toContain('objectDraft.value ?? buildObjectReviewDraft(activePhoto.value)');
    expect(workbench).toContain('<div v-if="displayedObjectDraft.trays.length" class="layer-toggles"');
    expect(workbench).toContain('<template v-for="tray in displayedObjectDraft.trays" :key="tray.key">');
    expect(workbench).not.toContain('<template v-if="showTechnicalObjectReview">');
    expect(workbench).toContain("'reference-label-box': !showTechnicalObjectReview && label.decision !== 'ADDED'");
    expect(workbench).toContain('.object-final-box.reference-label-box');
    expect(workbench).toContain('pointer-events: none');
    expect(workbench).toContain('正常标签与风险位置同时显示');
    expect(workbench).toContain('这些框以绿色正常框显示，可在提交前撤销');
    expect(workbench).not.toContain('这些框不会显示在照片上');
  });

  it('uses category-colored translucent fills while retaining tray ownership for optional label correction', () => {
    expect(workbench).toContain("'--overlay-fill': `${itemColor(item)}2e`");
    expect(workbench).toContain("'--overlay-fill': `${color}29`");
    expect(workbench).toContain('background: var(--overlay-fill)');
    expect(workbench).toContain('v-for="tray in displayedObjectDraft.trays"');
    expect(workbench).toContain('v-for="label in tray.labels"');
    expect(workbench).toContain('标签校正（可选）');
    const supplementLabel = workbench.match(/t\('([^']+)', \{ label: objectLabelText\(type\) \}\)/g);
    const labels = (supplementLabel ?? []).map(call => useT().zh(call.match(/t\('([^']+)'/)![1]!, { label: '白标' }));
    expect(labels).toContain('+ 补白标框');
  });

  it('separates optional existing-label supplementation from real missing-label defect review', () => {
    expect(workbench).toContain('标签数量参考');
    expect(workbench).toContain('按同批固定数量');
    expect(workbench).toContain('该图片可能存在模型未标注的白标或彩标');
    expect(workbench).toContain('仅提醒，不强制补标，不影响审核提交');
    expect(workbench).toContain('@click="beginLabelSupplement(type)"');
    expect(workbench).toContain('findTrayForLabelBox(draft, bbox)');
    expect(workbench).toContain('addSupplementalLabel(bbox)');
    expect(workbench).toContain('v-for="entry in addedLabelObjects"');
    expect(workbench).not.toContain('defaultLabelBox(tray)');
  });

  it('draws actual missing-label defects directly and supplements existing missed labels with one click', () => {
    expect(workbench).not.toContain("{ mode: 'box', key: 'R', text: '拉框' }");
    expect(workbench).toContain("{ label: 'MISSING_WHITE_LABEL', key: '1', text: '缺白标 · 画框' }");
    expect(workbench).toContain("{ label: 'MISSING_COLOR_LABEL', key: '2', text: '缺彩标 · 画框' }");
    expect(workbench).toContain("{ type: 'WHITE_LABEL', key: '5', text: '漏识白标 · 单击' }");
    expect(workbench).toContain("{ type: 'COLOR_LABEL', key: '6', text: '漏识彩标 · 单击' }");
    expect(workbench).toContain("type: 'supplement'");
    expect(workbench).toContain('suggestPointLabelBox(draft, type, x, y)');
    expect(workbench).toContain('addSupplementalLabelAt(event.clientX, event.clientY)');
    expect(workbench).toContain('只补模型漏识别');
  });

  it('puts AI review decisions on adjacent keyboard-row shortcuts without colliding with display layers', () => {
    expect(workbench.indexOf('<section class="must-act-card"'))
      .toBeLessThan(workbench.indexOf('class="object-review-card object-review-summary"'));
    expect(workbench).toContain("{ keys: 'Q / W / E / R / T', text: '确认 / 误报 / 缺白 / 缺彩 / 无法判断' }");
    const confirmLabel = workbench.match(/<Check \/> \{\{ t\('([^']+)', \{ label: labelText\(selectedItem\.aiLabel\) \}\) \}\} <kbd>Q<\/kbd>/);
    expect(confirmLabel).not.toBeNull();
    expect(useT().zh(confirmLabel![1]!, { label: '缺白标' })).toBe('确认问题：缺白标');
    expect(workbench).toContain('<Close /> 误报 / 无问题 <kbd>W</kbd>');
    for (const [label, copy, shortcut] of [
      ['MISSING_WHITE_LABEL', '缺白标', 'E'],
      ['MISSING_COLOR_LABEL', '缺彩标', 'R'],
      ['UNJUDGEABLE', '无法判断', 'T'],
    ]) {
      expect(workbench).toContain(`resolveSelected('${label}')">{{ labelText('${label}') }} <kbd>${shortcut}</kbd>`);
      expect(workbench).toContain(`get ${label}() { return '${copy}'; }`);
    }
    expect(workbench).toContain("white: { key: 'Z', text: '白标'");
    expect(workbench).toContain("color: { key: 'X', text: '彩标'");
  });

  it('allows shift-dragging the photo in every review mode, including on top of existing boxes', () => {
    expect(workbench).toContain("event.button === 1 || event.shiftKey || shiftPressed.value || toolMode.value === 'select'");
    expect(workbench.match(/if \(event\.shiftKey \|\| shiftPressed\.value\)/g)?.length).toBeGreaterThanOrEqual(2);
    expect(workbench).toContain("window.addEventListener('keyup', onShortcutKeyUp)");
    expect(workbench).toContain("window.addEventListener('blur', clearShiftShortcut)");
    expect(workbench).toContain("'shift-panning': shiftPressed");
  });

  it('space or enter on a fully reviewed batch opens the seven label checks, and submitting them opens the next waiting batch', () => {
    expect(workbench).toContain('if (allComplete.value) {');
    expect(workbench).toContain('if (!props.submitting) submitReview(true);');
    expect(workbench).toContain("emit('submit', toReviewRequest(drafts.value), keyboardConfirmed)");
    // Photo review no longer submits directly: it hands off to the seven-item label check dialog.
    expect(workbench).toContain('标签七项复核');
    // Shortcuts must not keep firing behind the open dialog.
    expect(workbench).toContain('if (props.shortcutsPaused) return;');
    expect(page).toContain(':shortcuts-paused="labelChecksVisible"');
    expect(page).toContain('@submit="openLabelChecks"');
    expect(page).toContain('!pendingPhotoReview.value || !labelChecksComplete.value || !atLeastOneApplicable.value) return;');
    expect(page).toContain('await openReview(next);');
  });

  it('releases the submitting state before queue refresh and keeps timeout retries idempotent', () => {
    expect(page).toContain('prepareLabelQcReviewAttempt(');
    expect(page).toContain('reviewRequestId: attempt.requestId');
    const warningKey = page.match(/ElMessage\.warning\(t\('([^']+)', \{ value1: String\(message\) \}\)\)/)?.[1];
    expect(warningKey).toBeDefined();
    expect(useT().zh(warningKey!, { value1: '超时' })).toBe('本批暂未确认提交成功，标注已保留，可直接重试：超时');
    expect(page).toContain('本批已提交成功，但待审列表刷新失败');
    expect(page.indexOf('submitting.value = false;', page.indexOf('async function submitReview')))
      .toBeLessThan(page.indexOf('await load();', page.indexOf('async function submitReview')));
    expect(api).toContain('{ timeout: 30_000 }');
  });
});
