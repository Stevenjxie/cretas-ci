export interface PrintableDocument {
  number: string;
  date?: string | null;
  party?: string | null;
  lines: Array<{ name: string; quantity: number | string; unit: string }>;
}

interface PrintLabels {
  title: string;
  number: string;
  date: string;
  party: string;
  name: string;
  quantity: string;
  unit: string;
}

export type PrintPaper = 'a4' | 'thermal';

export function renderPrintDocument(
  doc: PrintableDocument, heading: string, labels: PrintLabels, paper: PrintPaper,
): string {
  const escape = (value: string | number) => String(value)
    .replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;').replaceAll("'", '&#39;');
  const thermal = paper === 'thermal';
  return `<!doctype html><html><head><meta charset="utf-8"><title>${escape(doc.number)}</title>
  <style>
    @page { size: ${thermal ? '80mm 200mm' : 'A4'}; margin: ${thermal ? '4mm' : '14mm'}; }
    body { font: ${thermal ? '10pt' : '11pt'} system-ui, sans-serif; margin: 0 auto; color: #171717; overflow-wrap: anywhere; }
    h1 { font-size: 1.35em; margin: .4em 0; } p { margin: .3em 0; }
    header { margin-bottom: 1em; break-inside: avoid; }
    table { width: 100%; border-collapse: collapse; table-layout: fixed; }
    thead { display: table-header-group; }
    tr { break-inside: avoid; }
    th, td { padding: .4em .25em; text-align: start; border-bottom: 1px solid #777; }
    th:first-child { width: 52%; } th:nth-child(2), td:nth-child(2) { text-align: end; }
    @media screen { body { box-sizing: border-box; max-width: ${thermal ? '80mm' : '210mm'}; padding: ${thermal ? '4mm' : '10mm'}; } }
  </style></head><body data-paper="${paper}">
  <header><strong>${escape(heading)}</strong><h1>${escape(labels.title)}</h1>
    <p>${escape(labels.number)}: ${escape(doc.number)}</p>
    ${doc.date ? `<p>${escape(labels.date)}: ${escape(doc.date)}</p>` : ''}
    ${doc.party ? `<p>${escape(labels.party)}: ${escape(doc.party)}</p>` : ''}</header>
  <table><thead><tr><th scope="col">${escape(labels.name)}</th><th scope="col">${escape(labels.quantity)}</th><th scope="col">${escape(labels.unit)}</th></tr></thead>
  <tbody>${doc.lines.map(line => `<tr><td>${escape(line.name)}</td><td>${escape(line.quantity)}</td><td>${escape(line.unit)}</td></tr>`).join('')}</tbody></table>
  </body></html>`;
}
