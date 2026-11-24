import DOMPurify from 'dompurify';
import { describe, expect, it, vi } from 'vitest';
import { renderAiMarkdown } from '../aiMarkdown';

function render(source: string): HTMLElement {
  const root = document.createElement('div');
  root.innerHTML = renderAiMarkdown(source);
  return root;
}

describe('renderAiMarkdown', () => {
  it('keeps line breaks, paragraph blocks and number-unit pairs', () => {
    const body = render('产量 35,640.00 kg\n记录共 90 天\n\n另见 2026-11-01。');
    expect(body.querySelectorAll('p')).toHaveLength(2);
    expect(body.querySelectorAll('br')).toHaveLength(1);
    expect(body.textContent).toContain('35,640.00\u00a0kg');
    expect(body.textContent).toContain('90\u00a0天');
    expect(body.querySelector('.ai-answer-date')?.textContent).toBe('2026-11-01');
  });

  it('renders headings, nested lists and GFM tables', () => {
    const body = render('## 结论\n\n- 一项\n  - 子项\n\n| 产品 | 产量 |\n| --- | ---: |\n| A01 | 20 kg |');
    expect(body.querySelector('h2')?.textContent).toBe('结论');
    expect(body.querySelector('ul ul li')?.textContent).toContain('子项');
    expect(body.querySelector('thead th')?.textContent).toBe('产品');
    expect(body.querySelector('tbody td:last-child')?.textContent).toBe('20\u00a0kg');
  });

  it('strips internal text, scripts, handlers and unsafe links and preserves safe content', () => {
    const body = render('结果 20 kg raw_field /api/private\n\n<script>alert(1)</script>\n\n'
      + '<img src="/safe.png" onerror="alert(1)"> [unsafe](javascript:alert%281%29) [safe](https://example.com)');
    expect(body.textContent).toContain('结果');
    expect(body.textContent).not.toMatch(/raw_field|\/api\/private/);
    expect(body.querySelector('script, [onerror], [href^="javascript:"]')).toBeNull();
    expect(body.querySelectorAll('img[src="/safe.png"], a[href="https://example.com"]')).toHaveLength(2);
  });

  it('escapes the fallback when HTML sanitization fails', () => {
    vi.spyOn(DOMPurify, 'sanitize').mockImplementationOnce(() => { throw new Error('fixture'); });
    const body = render('<img src=x onerror=alert(1)>\n第二行 & 记录');
    expect(body.querySelector('img')).toBeNull();
    expect(body.querySelector('br')).not.toBeNull();
    expect(body.textContent).toContain('<img src=x onerror=alert(1)>');
    expect(body.textContent).toContain('第二行 & 记录');
  });

  it('returns empty HTML for empty and whitespace-only answers', () => {
    expect(renderAiMarkdown('')).toBe('');
    expect(renderAiMarkdown('\n ')).toBe('');
  });
});
