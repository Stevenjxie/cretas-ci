"""Compare the report body and the two files downloaded by the browser scenario."""

import argparse
import hashlib
import html
import json
import re
import unicodedata
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

import pymupdf


def normalized(text):
    text = unicodedata.normalize('NFKC', html.unescape(text)).replace('\\#', '#')
    return re.sub(r'[\s\u200b\u00ad]+', '', text)


def slide_text(path):
    with zipfile.ZipFile(path) as presentation:
        slides = sorted(
            (name for name in presentation.namelist() if re.fullmatch(r'ppt/slides/slide\d+\.xml', name)),
            key=lambda name: int(re.search(r'(\d+)\.xml$', name)[1]),
        )
        if len(slides) < 2:
            raise ValueError('PPTX needs a cover and at least one content slide')
        texts = []
        for name in slides:
            root = ET.fromstring(presentation.read(name))
            paragraphs = [''.join(p.itertext()) for p in root.findall('.//{*}t')]
            if not any(text.strip() for text in paragraphs):
                raise ValueError(f'Empty slide: {name}')
            texts.extend(paragraphs)
    return len(slides), '\n'.join(texts)


def compare_body(markdown, rendered, format_name):
    # Check every source line in order, retaining units, punctuation and all
    # digits. Extra slide headings and text wrapping do not shift the cursor.
    lines = [re.sub(r'^(#{1,6}|-)\s+', '', line.strip()) for line in markdown.splitlines() if line.strip()]
    if len(lines) < 5 or '经营解读与建议' not in lines or not any(re.search(r'\d.*[元%单]', line) for line in lines):
        raise ValueError('Downloaded Markdown lacks report sections, analysis or measured values')
    body = normalized(rendered)
    cursor = 0
    for number, line in enumerate(lines, start=1):
        expected = normalized(line)
        found = body.find(expected, cursor)
        if found < 0:
            raise ValueError(f'{format_name} differs from the downloaded report at non-empty line {number}')
        cursor = found + len(expected)
    return len(lines)


def check_page_measures(report, markdown):
    evidence = json.loads(report.with_name('report.json').read_text(encoding='utf-8'))
    scenario = next((item for item in evidence['scenarios']
                     if item['scenario'] == 'operating-report-export-readonly' and item['result'] == 'PASS'), None)
    if not scenario or not evidence['safetyPassed']:
        raise ValueError('Missing a passing read-only browser scenario')
    page = next((item for item in scenario['pageEvidence'] if f"report-{item.get('reportId')}" == report.name), None)
    if not page or page['reportGraphics']:
        raise ValueError('Missing matching browser evidence or this text-only checker cannot verify report graphics')
    bullets = '\n'.join(line for line in markdown.splitlines() if line.startswith('- '))
    measures = re.findall(r'[0-9]+(?:[.,][0-9]+)*\s*(?:元|%|单)', unicodedata.normalize('NFKC', bullets))
    joined = '\n'.join(re.sub(r'\s+', '', value) for value in measures)
    if not measures or page['measures'] != {'count': len(measures), 'sha256': hashlib.sha256(joined.encode()).hexdigest()}:
        raise ValueError('Downloaded Markdown measures differ from the browser report')
    return len(measures)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('report', type=Path, help='Path stem of the browser downloads, for example report-14801')
    args = parser.parse_args()
    report = args.report
    try:
        markdown = report.with_suffix('.md').read_text(encoding='utf-8')
        measures = check_page_measures(report, markdown)
        pdf_path = report.with_suffix('.pdf')
        with pdf_path.open('rb') as pdf_file:
            if pdf_file.read(5) != b'%PDF-':
                raise ValueError('Missing PDF signature')
        with pymupdf.open(pdf_path) as document:
            pages = len(document)
            pdf = '\n'.join(page.get_text() for page in document)
        slides, pptx = slide_text(report.with_suffix('.pptx'))
        compare_body(markdown, pdf, 'PDF')
        count = compare_body(markdown, pptx, 'PPTX')
    except (OSError, ValueError, ET.ParseError, zipfile.BadZipFile, pymupdf.FileDataError) as error:
        parser.exit(1, f'{error}\n')
    print(f'PASS: {measures} page measures and {count} report lines matched in {pages} PDF pages and {slides} PPTX slides')


if __name__ == '__main__':
    main()
