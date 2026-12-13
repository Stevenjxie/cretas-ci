import { useT } from '@/i18n-pilot/useT';
import { zipSync } from 'fflate';
import type { LabelQcTaskDetail } from '@/api/labelQc';

const { t: localize } = useT();

const JPEG_MIME_TYPE = 'image/jpeg';
const ZIP_MIME_TYPE = 'application/zip';

export interface PhotoArchive {
  blob: Blob;
  filename: string;
  photoCount: number;
}

function twoDigits(value: number): string {
  return String(value).padStart(2, '0');
}

export function archiveTimestamp(value: string): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    throw new Error(localize('quality.photoarchive.text_9bc3c1e14005'));
  }
  return [
    date.getFullYear(),
    twoDigits(date.getMonth() + 1),
    twoDigits(date.getDate()),
    '_',
    twoDigits(date.getHours()),
    twoDigits(date.getMinutes()),
    twoDigits(date.getSeconds()),
  ].join('');
}

export function safeArchiveName(value: string): string {
  const normalized = value
    .normalize('NFKC')
    .replace(/[<>:"/\\|?*\u0000-\u001f]/g, '_')
    .replace(/\s+/g, ' ')
    .replace(/[. ]+$/g, '')
    .trim();
  return (normalized || localize('quality.labelReview.unnamedSKU')).slice(0, 80);
}

export function photoArchiveEntryName(
  skuName: string,
  createdAt: string,
  sequence: number,
): string {
  return `${safeArchiveName(skuName)}_${archiveTimestamp(createdAt)}_${twoDigits(sequence)}.jpg`;
}

function isJpeg(bytes: Uint8Array): boolean {
  return bytes.length >= 3
    && bytes[0] === 0xff
    && bytes[1] === 0xd8
    && bytes[2] === 0xff;
}

async function canvasToJpeg(canvas: HTMLCanvasElement): Promise<Blob> {
  return new Promise((resolve, reject) => {
    canvas.toBlob(
      (blob) => {
        if (blob) resolve(blob);
        else reject(new Error(localize('quality.photoarchive.text_1d549186832a')));
      },
      JPEG_MIME_TYPE,
      0.92,
    );
  });
}

async function convertToJpeg(blob: Blob, originalBytes: Uint8Array): Promise<Uint8Array> {
  if (isJpeg(originalBytes)) return originalBytes;
  if (typeof createImageBitmap !== 'function') {
    throw new Error(localize('quality.photoarchive.text_80527fe005e9'));
  }

  const bitmap = await createImageBitmap(blob);
  try {
    const canvas = document.createElement('canvas');
    canvas.width = bitmap.width;
    canvas.height = bitmap.height;
    const context = canvas.getContext('2d');
    if (!context) throw new Error(localize('quality.photoarchive.text_bd1f92c090cb'));
    context.drawImage(bitmap, 0, 0);
    const jpeg = await canvasToJpeg(canvas);
    return new Uint8Array(await jpeg.arrayBuffer());
  } finally {
    bitmap.close();
  }
}

async function fetchJpeg(url: string): Promise<Uint8Array> {
  const response = await fetch(url);
  if (!response.ok) {
    throw new Error(localize('quality.photoarchive.text_3430f6d51d36', { status: response.status }));
  }
  const blob = await response.blob();
  const bytes = new Uint8Array(await blob.arrayBuffer());
  return convertToJpeg(blob, bytes);
}

async function createTaskPhotoEntries(
  detail: LabelQcTaskDetail,
): Promise<Record<string, Uint8Array>> {
  if (!detail.photos.length) {
    throw new Error(localize('quality.photoarchive.text_035e4cff664b'));
  }

  const photos = [...detail.photos].sort((left, right) => left.orderIndex - right.orderIndex);
  const entries: Record<string, Uint8Array> = {};
  for (const [index, photo] of photos.entries()) {
    if (!photo.imageUrl) {
      throw new Error(localize('quality.photoarchive.text_0793a3194db4', { number: index + 1 }));
    }
    const filename = photoArchiveEntryName(
      detail.task.skuName,
      detail.task.createdAt,
      index + 1,
    );
    entries[filename] = await fetchJpeg(photo.imageUrl);
  }
  return entries;
}

function zipPhotoEntries(entries: Record<string, Uint8Array>): Blob {
  const archiveBytes = zipSync(entries, { level: 0 });
  const archiveBuffer = archiveBytes.buffer.slice(
    archiveBytes.byteOffset,
    archiveBytes.byteOffset + archiveBytes.byteLength,
  ) as ArrayBuffer;
  return new Blob([archiveBuffer], { type: ZIP_MIME_TYPE });
}

export async function createPhotoArchive(detail: LabelQcTaskDetail): Promise<PhotoArchive> {
  const entries = await createTaskPhotoEntries(detail);

  const basename = localize('quality.labelReview.photoBackup', { v0: safeArchiveName(detail.task.skuName), v1: archiveTimestamp(detail.task.createdAt) });
  return {
    blob: zipPhotoEntries(entries),
    filename: `${basename}.zip`,
    photoCount: detail.photos.length,
  };
}

export async function createBulkPhotoArchive(
  details: LabelQcTaskDetail[],
  exportedAt: string = new Date().toISOString(),
): Promise<PhotoArchive> {
  if (!details.length) {
    throw new Error(localize('quality.photoarchive.text_1cec895a1eed'));
  }

  const folders = details.map((detail, index) => {
    if (detail.task.status !== 'REVIEWED') {
      throw new Error(localize('quality.photoarchive.text_539b0ee2e6b1', { sku: detail.task.skuName }));
    }
    if (!detail.photos.length) {
      throw new Error(localize('quality.photoarchive.text_f9d3e7f1545c', { sku: detail.task.skuName }));
    }
    const batchName = safeArchiveName(detail.task.batchNumber.trim() || localize('quality.labelReview.unnamedBatch'));
    return [
      safeArchiveName(detail.task.skuName),
      archiveTimestamp(detail.task.createdAt),
      batchName,
      twoDigits(index + 1),
    ].join('_');
  });

  const entries: Record<string, Uint8Array> = {};
  let photoCount = 0;
  for (const [index, detail] of details.entries()) {
    const taskEntries = await createTaskPhotoEntries(detail);
    for (const [filename, bytes] of Object.entries(taskEntries)) {
      entries[`${folders[index]}/${filename}`] = bytes;
      photoCount += 1;
    }
  }

  return {
    blob: zipPhotoEntries(entries),
    filename: localize('quality.labelReview.qcPhotosBatchesZip', { v0: archiveTimestamp(exportedAt), v1: details.length }),
    photoCount,
  };
}

export function downloadPhotoArchive(archive: PhotoArchive): void {
  const url = URL.createObjectURL(archive.blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = archive.filename;
  anchor.style.display = 'none';
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  URL.revokeObjectURL(url);
}
