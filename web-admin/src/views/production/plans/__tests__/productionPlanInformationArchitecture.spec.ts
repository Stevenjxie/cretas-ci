import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { sourceWithChinese } from '@/i18n-pilot/sourceForTests';
import { useT } from '@/i18n-pilot/useT';

const source = sourceWithChinese(readFileSync(resolve(__dirname, '../list.vue'), 'utf8'));
const mainTableStart = source.indexOf('class="wide-table business-list-table"');
const operationLabel = source.indexOf('label="操作"', mainTableStart);
const operationStart = source.lastIndexOf('<CompatTableColumn', operationLabel);
const operationEnd = source.indexOf('</ProductionTable>', operationStart);
const operations = source.slice(operationStart, operationEnd);

describe('production plan list information architecture', () => {
  it('keeps high-frequency execution actions visible and moves low-frequency actions into more', () => {
    expect(operationStart).toBeGreaterThan(0);
    expect(source).toContain('class="plan-number-link"');
    expect(source).toContain('@click="handleViewPlan(row)"');
    expect(operations).toContain('v-if="canShowProductionActions(row)"');
    expect(operations).toContain('{{ processEntryActionLabel(row) }}');
    expect(operations).toContain('@click="openProcessEntry(row)"');
    expect(operations).toContain(':loading="entryPreparingPlanId === String(row.id)"');
    expect(operations).toContain(':disabled="entryPreparingPlanId !== null"');
    expect(operations).toContain('{{ settlementActionLabel(row) }}');
    expect(operations).toContain('@click="handlePrimarySettlementAction(row)"');
    expect(operations).toMatch(/>档案与核算<\/(el-button|UButton|CompatButton)>/);
    expect(operations).toMatch(/更多<(el-icon|span|CompatIcon)/);
    expect(operations).toContain('command="stop-production"');
    expect(operations).toContain('command="cancel"');
    // 2026-08-04: 「更多」一项都没有时不渲染按钮 (原先会弹出空白小方块);
    // 显隐闸与每一项的 v-if 同源于 productionMoreCommands, 行为断言见 productionMoreActions.spec.ts
    expect(operations).toContain('productionMoreCommands(row).length > 0');
    // PR #1538 改写行操作时丢掉的两个入口 (handleEditPlan / handleCopyPlan 一直都在, 只是没人调用)
    expect(operations).toContain('command="edit"');
    expect(operations).toContain('command="copy"');
    expect(source).toContain('void handleEditPlan(row);');
    expect(source).toContain('void handleCopyPlan(row);');
    expect(source).toContain("name: 'TransferCreate'");
    expect(source).toContain('productionPlanId: String(row.id)');
    expect(source).not.toContain('/generate-transfer`');
    expect(operations).not.toMatch(/生产操作<(el-icon|span|CompatIcon)/);
    expect(operations).not.toMatch(/生产单据<(el-icon|span|CompatIcon)/);
    expect(operations).not.toMatch(/追溯与核算<(el-icon|span|CompatIcon)/);
    expect(operations).not.toMatch(/>查看详情<\/(el-button|UButton|CompatButton)>/);
    expect(operations).not.toContain('RowActionMenu');
    // SYS1218-17: teleported UDropdownMenu must sit above the table rows.
    expect(source).toContain('body > [data-reka-popper-content-wrapper]');
    expect(source).toContain('z-index: 2000 !important');
    expect(operations).not.toMatch(/>确认入库<\/(el-button|UButton|CompatButton)>/);
    expect(source).toContain("return canWrite.value && isUnfinishedStatus(String(row.status || ''))");
  });

  it('consolidates documents, trace and accounting into one archive center', () => {
    expect(source).toContain('v-model="archiveCenterVisible"');
    const archiveTitle = source.match(/:title="t\('([^']+)', \{ value1: String\(archiveCenterPlan\?\.planNumber \|\| archiveCenterPlan\?\.id \|\| ''\) \}\)"/);
    expect(archiveTitle).not.toBeNull();
    expect(useT().zh(archiveTitle![1]!, { value1: 'PLAN-1' })).toBe('档案与核算 — PLAN-1');
    expect(source).toMatch(/<(?:el-tab-pane|CompatTabPane) label="生产单据" name="documents">/);
    expect(source).toMatch(/<(?:el-tab-pane|CompatTabPane) label="计划档案" name="trace">/);
    expect(source).toMatch(/<(?:el-tab-pane|CompatTabPane) label="汇总与核算" name="accounting">/);
    expect(source).toContain("openArchiveDocument('work-order')");
    expect(source).toContain("openArchiveDocument('material-requisition')");
    expect(source).toContain("openArchiveDocument('batching-sheet')");
    expect(source).toContain("openArchiveDocument('document-pack')");
    expect(source).toContain('@click="openArchiveTrace"');
    expect(source).toContain('@click="openArchiveSummary"');
    expect(source).toContain('@click="openArchiveYieldCost"');
  });

  it('keeps summaries available and explains the finished-batch gate for cost accounting', () => {
    expect(source).toContain('{{ yieldCostActionLabel(archiveCenterPlan) }}');
    expect(source).toContain('生产计划汇总');
    expect(source).toContain('成品出厂核算（结单后）');
    expect(source).toContain('当前可先查看「生产计划汇总」');
    expect(source).toContain('实际耗用、出成率、成本、质检和证据属于完工批次事实');
  });

  it('consolidates import/export and selection-scoped batch actions', () => {
    expect(source).toContain('@command="handleDataCommand"');
    expect(source).toMatch(/导入\/导出<(el-icon|span|CompatIcon)/);
    expect(source).toContain('v-if="productionBatchMode && selectedPlans.length > 0"');
    expect(source).toContain('{{ productionBatchMode ? \'退出批量打印\' : \'批量打印\' }}');
    expect(source).toContain('批量操作 ({{ selectedPlans.length }})');
  });

  it('offers one selectable production document pack request without three print windows', () => {
    expect(source).toContain('生产单据包 PDF');
    expect(source).toContain('一次下载工单、领料单和配料单');
    expect(source).toContain('v-for="chapter in PRODUCTION_DOCUMENT_CHAPTERS"');
    expect(source).toContain('不会打开三个打印窗口');
    expect(source).not.toContain('window.open(');
  });

  it('uses localized actual quantities and business sales-order navigation', () => {
    expect(source).toContain('{{ formatPlanActualQuantity(row) }}');
    expect(source).toContain('{{ sourceOrderDisplay(row) }}');
    expect(source).toContain('@click="openSourceOrder(row)"');
    expect(source).not.toContain('{{ viewPlan.actualQuantity || \'-\' }}');
  });

  it('keeps the complete footer summary on the same keyword and status filters as the list', () => {
    expect(source).toContain("...(searchForm.value.status ? { status: searchForm.value.status } : {})");
    expect(source).toContain("...(searchForm.value.keyword.trim() ? { keyword: searchForm.value.keyword.trim() } : {})");
    expect(source).toContain("useListSummary('productionPlan', summaryRequest)");
    expect(source).toContain(':stats="footerSummary?.stats ?? []"');
  });

  it('shows finished products as the primary identity and keeps the workflow route behind a compact preview', () => {
    expect(source).toContain('label="生产成品"');
    expect(source).toContain('{{ planFinishedProductNames(row).join(\'、\') }}');
    expect(source).toContain('aria-label="预览工序路线"');
    expect(source).toMatch(/>工序图<\/(el-button|UButton|CompatButton)>/);
    expect(source).toContain('<WorkflowRoutePreview');
    expect(source).toContain('item.workflowId === selectedWorkflowId');
    expect(source).toContain('item.definitionVersion === selectedWorkflowVersion');
    const pinnedRouteError = source.match(/t\('([^']+)', \{ value1: String\(selectedWorkflowVersion\) \}\)/);
    expect(pinnedRouteError).not.toBeNull();
    expect(useT().zh(pinnedRouteError![1]!, { value1: 7 })).toBe('未读取到计划固定的工序路线 v7');
  });

  it('separates inventory-production summaries from sales-order final settlement', () => {
    expect(source).toContain("return row.sourceType === 'SAFETY_STOCK' ? '生产小结' : '核对结单'");
    expect(source).toContain('command="stop-production"');
    // 存货生产专属项的判据已移入 productionMoreActions.ts (与「更多」显隐闸同源),
    // 「撤销小结/停产只对存货生产出现」的行为断言在 productionMoreActions.spec.ts
    expect(source).toContain("hasProductionMoreCommand(row, 'reverse-interim-settle')");
    expect(source).toContain('label="计划成品数量"');
    expect(source).toContain('数量来自销售订单产品行，创建生产计划时不可修改');
  });

  it('treats inventory production as open quantity and reports one precise entry error', () => {
    expect(source).toContain("row.sourceType === 'SAFETY_STOCK'");
    expect(source).toContain("return '按实际报工'");
    expect(source).toContain("handleCatchError(error, '生产批次准备失败，请检查网络后重试')");
    expect(source).not.toContain('Workflow 批次尚未准备完成，暂不能逐道录入');
  });

  it('shows the production type and never presents stock production as a fixed quantity', () => {
    expect(source).toContain('label="生产类型"');
    expect(source).toContain('{{ productionPlanTypeLabel(row) }}');
    expect(source).toContain("productionPlanType(row) === 'ORDER'");
    const formatterStart = source.indexOf('function formatPlanDisplayQuantity');
    const formatter = source.slice(formatterStart, source.indexOf('// raw-centric', formatterStart));
    expect(formatter).toContain("if (row.sourceType === 'SAFETY_STOCK')");
    expect(formatter).toContain("return '按实际报工'");
    expect(formatter).not.toContain('plannedQuantity || 0');
  });

  it('offers only inventory production and sales-order production for new plans', () => {
    const sourceTypeControls = source.match(/<(el-radio-group|CompatRadioGroup) v-model="planForm.sourceType"[\s\S]*?<\/\1>/)?.[0] ?? '';
    expect(sourceTypeControls, '来源类型单选组必须存在').not.toBe('');
    expect(sourceTypeControls).toContain('label="SAFETY_STOCK"');
    expect(sourceTypeControls).toContain('label="CUSTOMER_ORDER"');
    expect(sourceTypeControls).not.toContain('label="MANUAL"');
    expect(sourceTypeControls).not.toContain('label="AI_FORECAST"');
  });
});
