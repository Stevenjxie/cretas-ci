"""Financial PPT Generator — Dynamic slide generation with chart images and AI analysis."""
import base64
import io
import logging
import re
from typing import Dict, List, Optional

from common.locale import DEFAULT_LANGUAGE
from smartbi.services.financial.export_conclusions import conclusion_rows
from smartbi.services.financial.ppt_locale import PPT_TEXT
from datetime import datetime

logger = logging.getLogger(__name__)

# Chart type display names
CHART_DISPLAY_NAMES = PPT_TEXT[DEFAULT_LANGUAGE]["chartNames"]


_PPT_TOKEN_RE = re.compile(r"[A-Za-z0-9]+(?:[-_][A-Za-z0-9]+)*|[^\x00-\x7F]|[^\r\n]")


def _ppt_token_units(token: str) -> int:
    """Return the display width used by the PPT wrapping policy."""
    if token.isspace():
        return len(token)
    if token.isascii():
        return len(token)
    return sum(2 if ord(char) > 127 else 1 for char in token)


def _is_single_cjk_token(token: str) -> bool:
    """Whether ``token`` is one CJK ideograph that can move as a whole."""
    if len(token) != 1:
        return False
    codepoint = ord(token)
    return (
        0x3400 <= codepoint <= 0x4DBF
        or 0x4E00 <= codepoint <= 0x9FFF
        or 0xF900 <= codepoint <= 0xFAFF
        or 0x20000 <= codepoint <= 0x2FA1F
    )


def _rebalance_ppt_tail(lines: List[str], max_units: int) -> None:
    """Avoid a visually orphaned final CJK character without splitting tokens.

    This only rebalances the final two lines of one explicit paragraph.  A
    whole CJK token is moved from the preceding line, so ASCII identifiers
    (for example ``sales_order_item_id``) are never split or rewritten.
    """
    if len(lines) < 2 or not _is_single_cjk_token(lines[-1]):
        return

    previous = lines[-2]
    previous_tokens = _PPT_TOKEN_RE.findall(previous)
    if not previous_tokens or not _is_single_cjk_token(previous_tokens[-1]):
        return

    moved_token = previous_tokens[-1]
    candidate_previous = previous[:-len(moved_token)]
    if not candidate_previous:
        return

    candidate_tail = moved_token + lines[-1]
    if _ppt_token_units(candidate_tail) > max_units:
        return

    lines[-2:] = [candidate_previous, candidate_tail]


def _wrap_for_ppt(text: str, max_units: int = 46) -> List[str]:
    """Wrap mixed Chinese/ASCII text without splitting identifiers or facts.

    ``textwrap.wrap`` treats an identifier such as ``AVAILABLE`` as a long
    word and, by default, splits it at the page boundary.  Tokenizing ASCII
    identifiers separately lets Chinese prose wrap character-by-character
    while keeping source names, status values, and units intact.
    """
    lines: List[str] = []
    for paragraph in str(text).splitlines() or ['']:
        tokens = _PPT_TOKEN_RE.findall(paragraph)
        paragraph_lines: List[str] = []
        current: List[str] = []
        units = 0
        for token in tokens:
            token_units = _ppt_token_units(token)
            if current and units + token_units > max_units:
                paragraph_lines.append(''.join(current).rstrip())
                current = []
                units = 0
                if token.isspace():
                    continue
            if not current and token.isspace():
                continue
            # Keep an unusually long identifier whole; splitting it would
            # make a source/status fact unsearchable in the generated deck.
            current.append(token)
            units += token_units
        paragraph_lines.append(''.join(current).rstrip())
        # The narrow analysis pages are the only layout that needs this
        # cosmetic tail balance; keep the full-width conclusion wrapping
        # unchanged.
        if max_units == 46:
            _rebalance_ppt_tail(paragraph_lines, max_units)
        lines.extend(paragraph_lines)
    return lines


class FinancialPPTGenerator:
    """Generate PPTX with dynamic number of chart slides."""

    def generate(self, chart_images: Dict[str, str],
                 analysis_results: Dict[str, str],
                 company_name: str = "白垩纪科技",
                 year: int = 2026,
                 period_type: str = "year",
                 start_month: int = 1, end_month: int = 12,
                 kpi_summary: Optional[Dict] = None,
                 template: str = "default",
                 headline: Optional[Dict] = None,
                 findings: Optional[Dict[str, List[str]]] = None,
                 chart_titles: Optional[Dict[str, str]] = None,
                 period_label: Optional[str] = None,
                 report_title: Optional[str] = None,
                 locale: str = DEFAULT_LANGUAGE) -> bytes:
        """Generate PPTX bytes from chart images and analysis results."""
        try:
            from pptx import Presentation
            from pptx.util import Inches, Pt, Emu  # noqa: F401 — Emu re-exported for caller use
            from pptx.dml.color import RGBColor
            from pptx.enum.text import PP_ALIGN, MSO_ANCHOR  # noqa: F401 — MSO_ANCHOR re-exported for caller use
        except ImportError:
            raise RuntimeError("python-pptx not installed. Run: pip install python-pptx>=0.6.23")

        text = PPT_TEXT[locale]
        prs = Presentation()
        prs.slide_width = Inches(13.333)
        prs.slide_height = Inches(7.5)

        # Colors
        BLUE = RGBColor(0x1B, 0x65, 0xA8)
        WHITE = RGBColor(0xFF, 0xFF, 0xFF)
        DARK = RGBColor(0x2C, 0x3E, 0x50)
        GRAY = RGBColor(0x6B, 0x77, 0x8C)
        GREEN = RGBColor(0x36, 0xB3, 0x7E)  # noqa: F841

        period_label = period_label or self._period_label(text, year, period_type, start_month, end_month)

        # --- Slide 1: Cover ---
        slide = prs.slides.add_slide(prs.slide_layouts[6])  # Blank
        # Background
        bg = slide.background.fill
        bg.solid()
        bg.fore_color.rgb = BLUE
        # Title
        self._add_text(slide, company_name, Inches(1), Inches(2), Inches(11), Inches(1.2),
                       font_size=Pt(44), color=WHITE, bold=True, alignment=PP_ALIGN.CENTER)
        self._add_text(slide, report_title or text["title"], Inches(1), Inches(3.2), Inches(11), Inches(0.8),
                       font_size=Pt(32), color=WHITE, alignment=PP_ALIGN.CENTER)
        self._add_text(slide, period_label, Inches(1), Inches(4.2), Inches(11), Inches(0.6),
                       font_size=Pt(20), color=RGBColor(0xBF, 0xDB, 0xFE), alignment=PP_ALIGN.CENTER)
        self._add_text(slide, text["generatedDate"].format(date=datetime.now().strftime('%Y-%m-%d')),
                       Inches(1), Inches(6.5), Inches(11), Inches(0.4),
                       font_size=Pt(14), color=RGBColor(0x93, 0xC5, 0xFD), alignment=PP_ALIGN.CENTER)

        # Rule conclusions precede KPI/chart/AI pages. Wrap and paginate rather
        # than truncating long findings or allowing text to run off the slide.
        rows = conclusion_rows(headline, findings, labels=text)
        lines = []
        for title, finding in rows:
            for paragraph in (title + text["separator"] + finding).splitlines():
                # Conclusions are rendered in a full-width 12-inch text box.
                # Keep the historical ~46-character line capacity (about 92
                # mixed-width units) so a short visible fact remains
                # searchable as one phrase; provenance/analysis panels retain
                # the narrower source-safe wrapping below.
                lines.extend(_wrap_for_ppt(paragraph, max_units=92) or [''])
            lines.append('')
        for start in range(0, len(lines), 15):
            slide = prs.slides.add_slide(prs.slide_layouts[6])
            title = text["findings" if start == 0 else "findingsContinued"]
            self._add_text(slide, title, Inches(0.5), Inches(0.3), Inches(12), Inches(0.7),
                           font_size=Pt(28), color=BLUE, bold=True)
            self._add_text(slide, '\n'.join(lines[start:start + 15]),
                           Inches(0.5), Inches(1.2), Inches(12), Inches(5.8),
                           font_size=Pt(18), color=DARK)

        # --- Slide 2: Executive Summary (if KPI summary provided) ---
        if kpi_summary:
            slide = prs.slides.add_slide(prs.slide_layouts[6])
            self._add_text(slide, text["executiveSummary"], Inches(0.5), Inches(0.3), Inches(12), Inches(0.7),
                           font_size=Pt(28), color=BLUE, bold=True)
            # Add KPI cards as text boxes
            kpi_items = kpi_summary.get('items', [])
            for i, kpi in enumerate(kpi_items[:8]):
                col = i % 4
                row = i // 4
                x = Inches(0.5 + col * 3.1)
                y = Inches(1.5 + row * 2.5)
                self._add_kpi_card(slide, kpi, x, y, Inches(2.8), Inches(2.0),
                                   BLUE, WHITE, DARK, GRAY)

        # --- Slides 3..N+2: Chart slides ---
        chart_order = list(CHART_DISPLAY_NAMES.keys())
        # Include charts in defined order, then any extra
        ordered_types = [ct for ct in chart_order if ct in chart_images]
        extra_types = [ct for ct in chart_images if ct not in chart_order]
        ordered_types.extend(extra_types)

        for chart_type in ordered_types:
            img_b64 = chart_images.get(chart_type, '')
            analysis = analysis_results.get(chart_type, '')
            display_name = (chart_titles or {}).get(chart_type) or text["chartNames"].get(chart_type, chart_type)

            slide = prs.slides.add_slide(prs.slide_layouts[6])
            # Title bar
            self._add_text(slide, display_name, Inches(0.5), Inches(0.2), Inches(12), Inches(0.6),
                           font_size=Pt(24), color=BLUE, bold=True)

            # Chart image (left 65%)
            if img_b64:
                try:
                    img_data = base64.b64decode(img_b64.split(',')[-1] if ',' in img_b64 else img_b64)
                    img_stream = io.BytesIO(img_data)
                    slide.shapes.add_picture(img_stream, Inches(0.3), Inches(1.0),
                                             Inches(8.5), Inches(5.5))
                except Exception as e:
                    logger.warning(f"Failed to embed chart image for {chart_type}: {e}")
                    self._add_text(slide, text["imageError"].format(chart=display_name),
                                   Inches(0.3), Inches(3), Inches(8.5), Inches(1),
                                   font_size=Pt(16), color=GRAY)
            else:
                # No image provided — show placeholder
                self._add_text(slide, text["imageMissing"].format(chart=display_name),
                               Inches(0.3), Inches(3), Inches(8.5), Inches(1),
                               font_size=Pt(16), color=GRAY)

            # Analysis panel (right 35%)
            if analysis and report_title:
                # Factory facts and provenance are not AI prose. Preserve every
                # line on dedicated pages instead of truncating a narrow panel.
                lines = []
                for paragraph in analysis.splitlines():
                    lines.extend(_wrap_for_ppt(paragraph) or [''])
                for start in range(0, len(lines), 15):
                    page = prs.slides.add_slide(prs.slide_layouts[6])
                    self._add_text(page, display_name + " · " + text["ruleSources"], Inches(.5), Inches(.3), Inches(12), Inches(.7),
                                   font_size=Pt(24), color=BLUE, bold=True)
                    self._add_text(page, '\n'.join(lines[start:start+15]), Inches(.5), Inches(1.2), Inches(12), Inches(5.8),
                                   font_size=Pt(18), color=DARK)
            elif analysis:
                self._add_text(slide, text["aiAnalysis"], Inches(9.0), Inches(1.0), Inches(4), Inches(0.5),
                               font_size=Pt(16), color=BLUE, bold=True)
                self._add_text(slide, analysis[:800], Inches(9.0), Inches(1.6), Inches(4), Inches(5.0),
                               font_size=Pt(11), color=DARK, word_wrap=True)

        # --- Last Slide: Conclusion ---
        slide = prs.slides.add_slide(prs.slide_layouts[6])
        bg = slide.background.fill
        bg.solid()
        bg.fore_color.rgb = BLUE
        self._add_text(slide, text["thanks"], Inches(1), Inches(2.5), Inches(11), Inches(1.2),
                       font_size=Pt(48), color=WHITE, bold=True, alignment=PP_ALIGN.CENTER)
        self._add_text(slide, f"{company_name} · {period_label}",
                       Inches(1), Inches(4.0), Inches(11), Inches(0.6),
                       font_size=Pt(20), color=RGBColor(0xBF, 0xDB, 0xFE), alignment=PP_ALIGN.CENTER)
        self._add_text(slide, text["attribution"],
                       Inches(1), Inches(5.0), Inches(11), Inches(0.4),
                       font_size=Pt(14), color=RGBColor(0x93, 0xC5, 0xFD), alignment=PP_ALIGN.CENTER)

        # Save to bytes
        output = io.BytesIO()
        prs.save(output)
        return output.getvalue()

    def _add_text(self, slide, text, left, top, width, height,
                  font_size=None, color=None, bold=False,
                  alignment=None, word_wrap=True):
        from pptx.util import Pt as PtUtil
        if font_size is None:
            font_size = PtUtil(12)
        txBox = slide.shapes.add_textbox(left, top, width, height)
        tf = txBox.text_frame
        tf.word_wrap = word_wrap
        p = tf.paragraphs[0]
        p.text = text
        p.font.size = font_size
        if color:
            p.font.color.rgb = color
        p.font.bold = bold
        if alignment:
            p.alignment = alignment
        # Set font to support Chinese
        p.font.name = '微软雅黑'

    def _add_kpi_card(self, slide, kpi, x, y, w, h, blue, white, dark, gray):
        from pptx.util import Pt
        from pptx.enum.text import PP_ALIGN
        from pptx.enum.shapes import MSO_SHAPE
        # Card background shape
        shape = slide.shapes.add_shape(MSO_SHAPE.ROUNDED_RECTANGLE, x, y, w, h)
        shape.fill.solid()
        shape.fill.fore_color.rgb = white
        shape.line.color.rgb = blue

        label = kpi.get('label', '')
        value = str(kpi.get('value', ''))
        unit = kpi.get('unit', '')

        from pptx.util import Inches as InchesUtil
        self._add_text(slide, label, x, y, w, InchesUtil(0.3),
                       font_size=Pt(12), color=gray, alignment=PP_ALIGN.CENTER)
        self._add_text(slide, f"{value}{unit}", x, y + InchesUtil(0.4), w, InchesUtil(0.4),
                       font_size=Pt(24), color=dark, bold=True, alignment=PP_ALIGN.CENTER)

    def _period_label(self, text, year, period_type, start_month, end_month):
        key = "range"
        if period_type == "year":
            key = "year"
        elif period_type == "month" and start_month == end_month:
            key = "month"
        return text[key].format(year=year, start=start_month, end=end_month)
