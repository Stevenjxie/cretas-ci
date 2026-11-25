export function staticImports(code: string): string[];
export function htmlRoots(html: string): string[];
export function closure(roots: string[], readFile: (rel: string) => string | undefined): { files: string[]; missing: string[] };
export interface ClosureResult {
  pdfLibInClosure: boolean;
  defaultLocale: string;
  localesInClosure: string[];
}
export function verdict(result: ClosureResult): string[];
