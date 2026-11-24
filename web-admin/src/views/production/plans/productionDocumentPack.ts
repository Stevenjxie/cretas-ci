import { useT } from '@/i18n-pilot/useT';
import type { AxiosError, AxiosRequestConfig, AxiosResponse } from 'axios';
import { ElMessage } from 'element-plus';
import request from '@/api/request';

const { t: localize } = useT();

export const PRODUCTION_DOCUMENT_CHAPTERS = [
  { value: 'work-order', get label() { return localize('production.productiondocumentpack.label_ab2f0c85a7aa'); } },
  { value: 'material-requisition', get label() { return localize('production.productiondocumentpack.label_17b4e90233e2'); } },
  { value: 'batching-sheet', get label() { return localize('production.productiondocumentpack.label_147ccc80903a'); } },
] as const;

export type ProductionDocumentChapter = typeof PRODUCTION_DOCUMENT_CHAPTERS[number]['value'];

export const DEFAULT_PRODUCTION_DOCUMENT_CHAPTERS: ProductionDocumentChapter[] =
  PRODUCTION_DOCUMENT_CHAPTERS.map(({ value }) => value);

type BlobRequestConfig = AxiosRequestConfig & { _keepResponse?: boolean };

export function normalizeProductionDocumentChapters(
  chapters: readonly string[],
): ProductionDocumentChapter[] {
  const requested = new Set(chapters);
  return DEFAULT_PRODUCTION_DOCUMENT_CHAPTERS.filter((chapter) => requested.has(chapter));
}

export function productionDocumentPackRequest(
  factoryId: string,
  planId: string,
  chapters: readonly string[],
) {
  const selected = normalizeProductionDocumentChapters(chapters);
  if (!factoryId.trim()) throw new Error(localize('production.productiondocumentpack.text_1586b2908377'));
  if (!planId.trim()) throw new Error(localize('production.productiondocumentpack.text_a3da41abedf1'));
  if (selected.length === 0) throw new Error(localize('production.productiondocumentpack.text_34a7b3423306'));
  return {
    url: `/${factoryId}/print/production-document-pack/${planId}`,
    params: { chapters: selected.join(',') },
  };
}

export async function downloadProductionDocumentPack(
  factoryId: string,
  planId: string,
  planNumber: string,
  chapters: readonly string[],
): Promise<void> {
  let contract: ReturnType<typeof productionDocumentPackRequest>;
  try {
    contract = productionDocumentPackRequest(factoryId, planId, chapters);
  } catch (error) {
    ElMessage.warning(error instanceof Error ? error.message : localize('production.productiondocumentpack.text_effd76a1cc1a'));
    return;
  }

  const config: BlobRequestConfig = {
    responseType: 'blob',
    params: contract.params,
    _keepResponse: true,
  };

  let response: AxiosResponse<Blob>;
  try {
    response = await request.get(contract.url, config) as unknown as AxiosResponse<Blob>;
  } catch (error) {
    const status = (error as AxiosError)?.response?.status;
    if (status === 403) {
      ElMessage.error(localize('production.productiondocumentpack.text_2979265b797b'));
    } else if (status === 404) {
      ElMessage.error(localize('production.productiondocumentpack.text_8332d84e524d'));
    } else if (status === 409 || status === 422) {
      ElMessage.error(localize('production.productiondocumentpack.text_6ed4c1a46385'));
    } else if (status === 502) {
      ElMessage.error(localize('production.productiondocumentpack.text_0f5dd9258a40'));
    } else {
      ElMessage.error(localize('production.productiondocumentpack.text_f61862a043e7', { status: status ?? localize('production.productiondocumentpack.text_d536d47bd3da') }));
    }
    throw error;
  }

  const contentType = String(response.headers?.['content-type'] ?? '').toLowerCase();
  const blob = response.data instanceof Blob
    ? response.data
    : new Blob([response.data], { type: contentType || 'application/pdf' });
  const effectiveContentType = contentType || String(blob.type || '').toLowerCase();
  if (blob.size === 0 || !effectiveContentType.includes('application/pdf')) {
    ElMessage.error(localize('production.productiondocumentpack.text_0a611d14275c'));
    return;
  }

  const blobUrl = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = blobUrl;
  link.download = `生产单据包_${planNumber || planId}.pdf`;
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
  URL.revokeObjectURL(blobUrl);
  ElMessage.success(localize('production.productiondocumentpack.text_b054860a9936'));
}
