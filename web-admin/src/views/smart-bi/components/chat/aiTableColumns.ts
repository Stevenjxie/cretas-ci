/**
 * AI 对话里查询结果表格的表头 (AI 对话标准 V3 + G1)。
 *
 * 表头的取值顺序:
 *   1. 列名本身含中文 → 原样;
 *   2. web-admin 已有的列名映射 (api/smartbi/common.ts 的 COLUMN_NAME_MAP);
 *   3. 都没有 → 英文列名「照原样显示」。
 *
 * ⛔ 这里只负责「这一列叫什么」, 不负责「这一列要不要显示」: 查询结果的列一列都不许隐藏
 *    (隐藏数据列等于篡改答案)。仍是英文的列要靠后端 SQL 别名补中文名, 不靠前端藏。
 */
import { lookupColumnLabel } from '@/api/smartbi/common';

const HAS_CJK = /[一-鿿]/;

export function resolveColumnLabel(col: string): string {
  if (HAS_CJK.test(col)) return col;
  return lookupColumnLabel(col) ?? col;
}

/** 表格列数 ≤ 8: 全部列自适应宽度, 1440 宽下不横向滚动; 更宽的表维持固定最小列宽 (可横滚)。 */
export const AI_TABLE_FIT_MAX_COLUMNS = 8;

export function columnMinWidth(columnCount: number): string | undefined {
  return columnCount <= AI_TABLE_FIT_MAX_COLUMNS ? undefined : '100';
}
