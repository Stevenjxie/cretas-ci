import DOMPurify from 'dompurify';
import { marked } from 'marked';
import { sanitizeCustomerAiText } from '@/views/smart-bi/components/chat/customerAiText';
import './aiMarkdown.css';

const NUMBER_UNIT_SPACE = /(\d)[ \t]+(?=(?:kg|mg|g|t|lb|mL|L|kWh|cm|mm|m²|m³|USD|EUR|CNY)(?![a-z\d])|[%％℃°¥€$]|公斤|千克|毫克|克|吨|毫升|升|万元|元|件|箱|包|天|小时)/giu;
const DATE = /\b(\d{4}-\d{2}-\d{2}(?: \d{2}:\d{2})?)\b/;

export function renderAiMarkdown(source: string | null | undefined, customerAnswer = true): string {
  if (!source?.trim()) return '';
  const text = customerAnswer ? sanitizeCustomerAiText(source) : source;
  try {
    const html = DOMPurify.sanitize(marked(text, { gfm: true, breaks: customerAnswer, async: false }));
    if (!customerAnswer || (!text.match(NUMBER_UNIT_SPACE) && !DATE.test(text))) return html;

    const template = document.createElement('template');
    template.innerHTML = html;
    const walker = document.createTreeWalker(template.content, NodeFilter.SHOW_TEXT);
    // Snapshot nodes before inserting spans so the walker never visits the new text.
    const nodes: Text[] = [];
    for (let node = walker.nextNode(); node; node = walker.nextNode()) nodes.push(node as Text);
    for (const node of nodes) {
      if (node.parentElement?.closest('pre, code, script, style, textarea, title')) continue;
      const parts = node.data.replace(NUMBER_UNIT_SPACE, '$1\u00a0').split(DATE);
      if (parts.length === 1) {
        node.data = parts[0];
        continue;
      }
      node.replaceWith(...parts.map((part, index) => {
        if (index % 2 === 0) return part;
        const span = document.createElement('span');
        span.className = 'ai-answer-date';
        span.textContent = part;
        return span;
      }));
    }
    return template.innerHTML;
  } catch {
    const escaped = text.replace(/[&<>"']/g, char => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
    })[char]!);
    return escaped.replace(/\r\n?|\n/g, '<br>');
  }
}
