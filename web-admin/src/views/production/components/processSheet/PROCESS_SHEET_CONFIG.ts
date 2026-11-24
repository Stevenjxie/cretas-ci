import { useT } from '@/i18n-pilot/useT';

const { t } = useT();

/**
 * SP-F 逐工序电子表格 — 配置描述符
 *
 * 工序配置 (修油 + 滚揉 + 焯水 + 去舌苔 + 熟制):
 *   - 修油 (xiuyou):     首道, 原料领料 → RAW MaterialConsumption, WIP 批生成.
 *   - 滚揉 (gunrou):     单上游 (修油), 出成率. G1 新增.
 *   - 焯水 (chaoshui):   单上游 (滚揉), 出成率.
 *   - 去舌苔 (qushetou): 单上游 (焯水), reverseInput 反推: input = scrap + output. G2 新增.
 *   - 熟制 (shuzhi):     混锅多来源分摊 + 调料 + labor.
 *
 * 「纯加配置铺全 6 道」的边界说明 (spec §6.2 审计):
 *   - 滚揉可纯加配置 (单上游, 无特殊公式). ✅ G1 完成.
 *   - 去舌苔需新增 'reverseInput' AutoCalc 类型 (投入=碎肉+产出反推). ✅ G2 完成.
 *   - 气调需新增更多 AutoCalc 类型 (单盒克重/每盒人工等), defer.
 *
 * clientRowId 全局唯一要求:
 *   后端删除 finder 按 (factory, plan, clientRowId) 查, **不含 processCode**,
 *   因此不同工序/不同行之间 clientRowId 不能碰撞. genClientRowId() 在 rowId 内
 *   编码了 processCode + timestamp + random 来保证唯一性.
 */

// =========================================================================
// 类型定义
// =========================================================================

/**
 * 列的输入类型.
 *
 * - dropdown   : 从库存/批次列表选择 (上游批次/原料批次).
 * - number     : 数字输入框.
 * - date       : 日期选择器 (单日).
 * - daterange  : 日期范围选择器 (开始日期 ~ 结束日期); 存为 [start, end] 字符串数组.
 * - auto       : 客户端自动计算 (即时反馈); 权威值来自后端响应.
 * - readonly   : 只读显示 (系统生成的批次号 / 派生的剩余量).
 * - text       : 自由文本输入.
 */
export type ColType = 'dropdown' | 'number' | 'date' | 'daterange' | 'auto' | 'readonly' | 'text';

/**
 * 自动计算公式标识.
 *
 * - yield        : 出成率 = 产出 / 投入 × 100
 * - remaining    : 剩余量 — 派生自后端库存端点 (§5), 前端只读展示, 不本地计算.
 * - totalHours   : 总工时 = Σ (时段时长 × 人数), 来自工时子表 laborSegments.
 * - reverseInput : 反推投入量 = scrap + output (去舌苔). G2 新增.
 * - finishedInbound      : 成品入库 = 实际生产 - 留样.
 * - finishedRemaining    : 成品初始剩余 = 入库.
 * - finishedWeight       : 成品重量 = 实际生产 × SKU 单位净重.
 * - finishedInboundWeight: 入库重量 = 入库数量 × SKU 单位净重.
 */
export type AutoCalc = 'yield' | 'remaining' | 'totalHours' | 'reverseInput'
  | 'finishedInbound' | 'finishedRemaining' | 'finishedWeight' | 'finishedInboundWeight';

/**
 * 单列描述符.
 *
 * @param key       - payload 字段名 (与 ProcessSheetRowRequest 对应).
 * @param label     - 表头显示文字.
 * @param type      - 列输入类型.
 * @param upstream  - dropdown 上游工序代码 (对应 PROCESS_SHEET_CONFIG 的 key),
 *                    指示该列的选项来自哪道工序的库存端点.
 * @param source    - dropdown 数据来源:
 *                      'raw'      → 从 GET /material-batches/status/AVAILABLE 拉原料批次 (首道).
 *                      'upstream' → 从上游工序库存端点拉 WIP 批次 (默认, 省略时即此值).
 * @param autoCalc  - type='auto' 时的公式标识.
 */
export interface ColDef {
  key: string;
  label: string;
  type: ColType;
  upstream?: string;
  /** 'raw' = 原料批次下拉 (修油首道); 'upstream' = 上游 WIP 批次下拉 (默认). */
  source?: 'raw' | 'upstream';
  autoCalc?: AutoCalc;
}

// =========================================================================
// 工序配置
// =========================================================================

/**
 * 配置表: 工序代码 → 列描述符数组.
 * 顺序即表格列顺序.
 *
 * G0 动态接线: ProcessSheet.vue 按产品 ProductWorkProcess 动态解析工序链,
 * 按工序名关键词子串匹配 → 列定义 key. upstream 字段此处写静态默认值,
 * G0 动态链解析会按链序自动将"前一道"传入 upstreamItems, 此处 upstream
 * 仅作 fallback 或文档说明, 不影响 G0 动态接线.
 * 全 6 道: 修油→滚揉(G1)→焯水→去舌苔(G2)→熟制→气调(G3b, 成品批+4 新 AutoCalc).
 */
export const PROCESS_SHEET_CONFIG: Record<string, ColDef[]> = {
  // -----------------------------------------------------------------------
  // 修油 (xiuyou) — 首道, 无上游工序 (直接消耗原料 MaterialBatch)
  // rawBatch → rawMaterialInputs[]; outWeight → rawInput.quantity
  // SP-G G3c: 副产(肥油等) 列 — byproductQty/byproductPrice → byproducts[{name:'副产',...}]
  // -----------------------------------------------------------------------
  xiuyou: [
    { key: 'rawBatch',        type: 'dropdown', get label() { return t('production.process_sheet_column.rawbatch_89c47ef5e018'); }, source: 'raw' }, // → rawMaterialInputs (选原料 MaterialBatch)
    { key: 'outWeight',       type: 'number',   get label() { return t('production.process_sheet_column.outweight_59f257f75628'); } },            // → rawInput.quantity
    { key: 'batch',           type: 'readonly', get label() { return t('production.process_sheet_column.batch_0e7bfc22e2c4'); } },                // 系统生成, 作下游下拉项
    { key: 'prodDate',        type: 'daterange', get label() { return t('production.process_sheet_column.proddate_5f7ee6022bd9'); } },
    { key: 'output',          type: 'number',   get label() { return t('production.process_sheet_column.output_ab174ab70771'); } },            // → outputQuantity
    { key: 'feedWeight',      type: 'auto',     get label() { return t('production.process_sheet_column.feedweight_2bb6ca91b6df'); } },            // 前端 = outWeight (即时反馈)
    { key: 'yieldRate',       type: 'auto',     autoCalc: 'yield',      get label() { return t('production.process_sheet_column.yieldrate_31c8dc6f97a1'); } },
    { key: 'byproductQty',   type: 'number',   get label() { return t('production.process_sheet_column.byproductqty_999438c7ebcf'); } },               // → byproducts[0].quantity (可空)
    { key: 'byproductPrice', type: 'number',   label: '副产回收单价(元/kg)' },    // → byproducts[0].unitPrice (可空)
    { key: 'totalHours',      type: 'auto',     autoCalc: 'totalHours', get label() { return t('production.process_sheet_column.totalhours_e4a6fd739d22'); } },
  ],

  // -----------------------------------------------------------------------
  // 滚揉 (gunrou) — 单上游 (修油), 镜像焯水结构. G1 新增.
  // upstreamBatch → upstreamSources[0]; before → inputQuantity; after → outputQuantity
  // 剩余量只读, 由后端库存端点派生.
  // SP-G G3c: 副产列 — byproductQty/byproductPrice → byproducts[{name:'副产',...}]
  // -----------------------------------------------------------------------
  gunrou: [
    { key: 'upstreamBatch',  type: 'dropdown', upstream: 'xiuyou',  get label() { return t('production.process_sheet_column.upstreambatch_5f56e7efe9d4'); } },   // G0 动态接线: label 通用(上游随产品工序链变)
    { key: 'batch',          type: 'readonly',                       get label() { return t('production.process_sheet_column.batch_0e7bfc22e2c4'); } },    // 系统生成
    { key: 'date',           type: 'daterange',                      get label() { return t('production.process_sheet_column.date_f8e3274f8fc5'); } },
    { key: 'before',         type: 'number',                         get label() { return t('production.process_sheet_column.before_905118441e2f'); } },    // → inputQuantity
    { key: 'after',          type: 'number',                         get label() { return t('production.process_sheet_column.after_fc59d2693952'); } },    // → outputQuantity
    { key: 'yieldRate',      type: 'auto',     autoCalc: 'yield',      get label() { return t('production.process_sheet_column.yieldrate_31c8dc6f97a1'); } },
    { key: 'remain',         type: 'auto',     autoCalc: 'remaining',  get label() { return t('production.process_sheet_column.remain_674b78f1893a'); } }, // 后端派生, 只读
    { key: 'byproductQty',  type: 'number',   get label() { return t('production.process_sheet_column.byproductqty_999438c7ebcf'); } },                          // → byproducts[0].quantity (可空)
    { key: 'byproductPrice', type: 'number',   label: '副产回收单价(元/kg)' },              // → byproducts[0].unitPrice (可空)
    { key: 'totalHours',     type: 'auto',     autoCalc: 'totalHours', get label() { return t('production.process_sheet_column.totalhours_e4a6fd739d22'); } },
  ],

  // -----------------------------------------------------------------------
  // 焯水 (chaoshui) — 单上游 (滚揉, G0 动态接线; 无滚揉时接修油)
  // upstreamBatch → upstreamSources[0]; before → inputQuantity; after → outputQuantity
  // 剩余量 (remain) 只读, 由后端库存端点派生 (spec §6.3 审计 F-1)
  // SP-G G3c: 副产列 — byproductQty/byproductPrice → byproducts[{name:'副产',...}]
  // 六膳门修油工序实际角色 = chaoshui/gunrou (普通), 肥油副产录此.
  // -----------------------------------------------------------------------
  chaoshui: [
    { key: 'upstreamBatch',  type: 'dropdown', upstream: 'gunrou',   get label() { return t('production.process_sheet_column.upstreambatch_5f56e7efe9d4'); } },   // G0 动态接线: label 通用(上游随产品工序链变)
    { key: 'batch',          type: 'readonly',                        get label() { return t('production.process_sheet_column.batch_0e7bfc22e2c4'); } },   // 系统生成
    { key: 'date',           type: 'daterange',                       get label() { return t('production.process_sheet_column.date_f8e3274f8fc5'); } },
    { key: 'before',         type: 'number',                          get label() { return t('production.process_sheet_column.before_905118441e2f'); } },   // → inputQuantity
    { key: 'after',          type: 'number',                          get label() { return t('production.process_sheet_column.after_fc59d2693952'); } },   // → outputQuantity
    { key: 'yieldRate',      type: 'auto',     autoCalc: 'yield',      get label() { return t('production.process_sheet_column.yieldrate_31c8dc6f97a1'); } },
    { key: 'remain',         type: 'auto',     autoCalc: 'remaining',  get label() { return t('production.process_sheet_column.remain_674b78f1893a'); } }, // 后端派生, 只读
    { key: 'byproductQty',  type: 'number',   get label() { return t('production.process_sheet_column.byproductqty_999438c7ebcf'); } },                          // → byproducts[0].quantity (可空)
    { key: 'byproductPrice', type: 'number',   label: '副产回收单价(元/kg)' },              // → byproducts[0].unitPrice (可空)
    { key: 'totalHours',     type: 'auto',     autoCalc: 'totalHours', get label() { return t('production.process_sheet_column.totalhours_e4a6fd739d22'); } },
  ],

  // -----------------------------------------------------------------------
  // 去舌苔 (qushetou) — 单上游 (焯水), reverseInput 反推. G2 新增.
  // upstreamBatch → upstreamSources[0]; input = scrap + output (反推); output → outputQuantity
  // feedQuantityKg = scrap + output (领用量 = 投入量)
  // -----------------------------------------------------------------------
  qushetou: [
    { key: 'upstreamBatch', type: 'dropdown', upstream: 'chaoshui', get label() { return t('production.process_sheet_column.upstreambatch_5f56e7efe9d4'); } },   // G0 动态接线: label 通用(上游随产品工序链变)
    { key: 'batch',         type: 'readonly',                        get label() { return t('production.process_sheet_column.batch_0e7bfc22e2c4'); } },   // 系统生成
    { key: 'date',          type: 'daterange',                       get label() { return t('production.process_sheet_column.date_90c79808ac19'); } },
    { key: 'scrap',         type: 'number',                          get label() { return t('production.process_sheet_column.scrap_6115a85d1373'); } },   // → 反推分量 (scrap)
    { key: 'output',        type: 'number',                          get label() { return t('production.process_sheet_column.output_fc59d2693952'); } },   // → outputQuantity
    { key: 'input',         type: 'auto',     autoCalc: 'reverseInput', get label() { return t('production.process_sheet_column.input_905118441e2f'); } }, // = scrap + output, 只读
    { key: 'yieldRate',     type: 'auto',     autoCalc: 'yield',        get label() { return t('production.process_sheet_column.yieldrate_31c8dc6f97a1'); } }, // = output / input × 100
    { key: 'remain',        type: 'auto',     autoCalc: 'remaining',    get label() { return t('production.process_sheet_column.remain_83137cea0b82'); } }, // 后端派生, 只读
    { key: 'totalHours',    type: 'auto',     autoCalc: 'totalHours',   get label() { return t('production.process_sheet_column.totalhours_e4a6fd739d22'); } },
  ],

  // -----------------------------------------------------------------------
  // 熟制 (shuzhi) — 混锅多来源 (G0 动态接线: 前道传入, 默认=去舌苔/焯水批)
  // upstreamBatch 多选 → upstreamSources[]; input → inputQuantity; output → outputQuantity
  // 剩余量只读 (同焯水)
  // -----------------------------------------------------------------------
  shuzhi: [
    { key: 'upstreamBatch', type: 'dropdown', upstream: 'qushetou', get label() { return t('production.process_sheet_column.upstreambatch_419db81fb6e8'); } }, // G0 动态接线: label 通用(上游随产品工序链变), 多选
    { key: 'batch',         type: 'readonly',                        get label() { return t('production.process_sheet_column.batch_0e7bfc22e2c4'); } },        // 系统生成
    { key: 'date',          type: 'daterange',                       get label() { return t('production.process_sheet_column.date_70d0c1b33626'); } },
    { key: 'input',         type: 'number',                          get label() { return t('production.process_sheet_column.input_905118441e2f'); } },        // → inputQuantity
    { key: 'output',        type: 'number',                          get label() { return t('production.process_sheet_column.output_fc59d2693952'); } },        // → outputQuantity
    { key: 'yieldRate',     type: 'auto',     autoCalc: 'yield',      get label() { return t('production.process_sheet_column.yieldrate_31c8dc6f97a1'); } },
    { key: 'remain',        type: 'auto',     autoCalc: 'remaining',  get label() { return t('production.process_sheet_column.remain_83137cea0b82'); } },       // 后端派生, 只读
    { key: 'totalHours',    type: 'auto',     autoCalc: 'totalHours', get label() { return t('production.process_sheet_column.totalhours_e4a6fd739d22'); } },
  ],

  // -----------------------------------------------------------------------
  // 气调 (qidiao) — 第 6 道, 成品批 (finished=true)
  //   操作员只录实际生产与留样；入库、初始剩余、成品重量和入库重量均由 SKU 快照派生。
  //   多包装规格属于仓储/销售，不进入生产报工。
  // -----------------------------------------------------------------------
  qidiao: [
    { key: 'upstreamBatch', type: 'dropdown', upstream: 'shuzhi', get label() { return t('production.process_sheet_column.upstreambatch_5f56e7efe9d4'); } }, // 熟制批次, 多选
    { key: 'batch',         type: 'readonly',                      get label() { return t('production.process_sheet_column.batch_297ad4ab4b1d'); } }, // 系统生成
    { key: 'date',          type: 'daterange',                     get label() { return t('production.process_sheet_column.date_5f7ee6022bd9'); } },
    { key: 'actualProd',    type: 'number',                        get label() { return t('production.process_sheet_column.actualprod_c2b581a18e3a'); } },
    { key: 'sample',        type: 'number',                        get label() { return t('production.process_sheet_column.sample_b5c9190241a8'); } },
    { key: 'storage',       type: 'auto', autoCalc: 'finishedInbound',       get label() { return t('production.process_sheet_column.storage_bc56d4011dc2'); } },
    { key: 'remainBox',     type: 'auto', autoCalc: 'finishedRemaining',     get label() { return t('production.process_sheet_column.remainbox_83137cea0b82'); } },
    { key: 'productWeight', type: 'auto', autoCalc: 'finishedWeight',        get label() { return t('production.process_sheet_column.productweight_2e57cc924a61'); } },
    { key: 'inboundWeight', type: 'auto', autoCalc: 'finishedInboundWeight', get label() { return t('production.process_sheet_column.inboundweight_c8d5071dc64a'); } },
    { key: 'totalHours',    type: 'auto', autoCalc: 'totalHours',            get label() { return t('production.process_sheet_column.totalhours_e4a6fd739d22'); } },
  ],
};

/**
 * G1 混批去硬编码 — 通用兜底列定义.
 *
 * 用于 PROCESS_SHEET_CONFIG 里查不到对应 processCode 的场景 (真正自定义命名的新工序,
 * 未映射到任何现有 archetype). 结构镜像 熟制(shuzhi): 单个 input/output 数字字段 +
 * 出成率/剩余量/总工时 自动列, 上游批次由 ProcessDataTable 的 isSingleSource/isMultiSource
 * 通用渲染块负责 (不依赖这里的 'upstreamBatch' 项, 该 key 已被排除渲染, 仅作文档占位).
 *
 * 当前 ProcessSheet.vue 的工序链解析 (resolveProcesses) 总是把未匹配关键词的工序位置性
 * 兜底映射到 'chaoshui'/'xiuyou' (已在 PROCESS_SHEET_CONFIG 里有列定义), 所以这个通用兜底
 * 在现有调用链下不会被触发 —— 它是防御性的面向未来扩展点: 若日后 processCode 直接透传
 * 真实工序标识 (不再折叠进 6 个 archetype), 任何未登记的新工序仍能渲染出可用的录入列,
 * 不会因为 PROCESS_SHEET_CONFIG[processCode] 查不到而变成空表格。
 */
export const GENERIC_FALLBACK_COLS: ColDef[] = [
  { key: 'upstreamBatch', type: 'dropdown',                       get label() { return t('production.process_sheet_column.upstreambatch_5f56e7efe9d4'); } },
  { key: 'batch',         type: 'readonly',                        get label() { return t('production.process_sheet_column.batch_0e7bfc22e2c4'); } },
  { key: 'date',          type: 'daterange',                       get label() { return t('production.process_sheet_column.date_70d0c1b33626'); } },
  { key: 'input',         type: 'number',                          get label() { return t('production.process_sheet_column.input_905118441e2f'); } },
  { key: 'output',        type: 'number',                          get label() { return t('production.process_sheet_column.output_fc59d2693952'); } },
  { key: 'yieldRate',     type: 'auto',     autoCalc: 'yield',      get label() { return t('production.process_sheet_column.yieldrate_31c8dc6f97a1'); } },
  { key: 'remain',        type: 'auto',     autoCalc: 'remaining',  get label() { return t('production.process_sheet_column.remain_83137cea0b82'); } },
  { key: 'totalHours',    type: 'auto',     autoCalc: 'totalHours', get label() { return t('production.process_sheet_column.totalhours_e4a6fd739d22'); } },
];

// =========================================================================
// clientRowId 生成工具
// =========================================================================

/**
 * 生成全局唯一的 clientRowId.
 *
 * 格式: `{processCode}-{timestamp}-{random6hex}`
 *
 * 为什么 processCode 必须编码进 id:
 *   后端删除端点 `DELETE .../row/{clientRowId}` 的 finder 以
 *   (factory, plan, clientRowId) 查行, **不含 processCode**.
 *   若修油和焯水各有一行均用 `row-{timestamp}` 等无前缀 id,
 *   在毫秒级并发下存在碰撞风险. 编码 processCode 后不同工序
 *   之间天然不会碰撞.
 *
 * @param processCode - 工序代码 (如 "xiuyou" / "gunrou" / "chaoshui" / "qushetou" / "shuzhi").
 */
export function genClientRowId(processCode: string): string {
  const ts = Date.now().toString(36);                      // base36 timestamp
  const rnd = Math.floor(Math.random() * 0xffffff).toString(16).padStart(6, '0');
  return `${processCode}-${ts}-${rnd}`;
}
