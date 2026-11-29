/**
 * 综合分析条目整理 (B530, Steve 11-28)：去重 + 前 N 条。
 *
 * 判重口径：去掉 Markdown 标记、空白和中英文标点后比较；一条被另一条完整包含时只留更长的那条
 * （同一个结论常以「短句」和「带数字的长句」各出现一次）。顺序按第一次出现保留。
 */
export const SUMMARY_TOP = 5;

const MARKUP = /[*_`~#>|]/g;
const PUNCT = /[\s\p{P}]/gu;

export function summaryKey(text: string): string {
  return text.replace(MARKUP, '').replace(PUNCT, '').toLocaleLowerCase();
}

export function dedupeSummaryItems(items: readonly (string | null | undefined)[]): string[] {
  const kept: { text: string; key: string }[] = [];
  for (const raw of items) {
    const text = raw?.trim();
    if (!text) continue;
    const key = summaryKey(text);
    if (!key) continue;
    const covering = kept.findIndex(item => item.key.includes(key));
    if (covering >= 0) continue;
    const covered = kept.findIndex(item => key.includes(item.key));
    if (covered >= 0) {
      kept[covered] = { text, key };
      // A longer item can cover several shorter ones; drop the rest.
      for (let i = kept.length - 1; i > covered; i--) if (key.includes(kept[i].key)) kept.splice(i, 1);
      continue;
    }
    kept.push({ text, key });
  }
  return kept.map(item => item.text);
}
