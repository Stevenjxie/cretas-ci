import { apiClient } from './apiClient';
import i18n from 'i18next';

export async function getBusinessFileUrl(path: string): Promise<string> {
  const response = await apiClient.get<{ success?: boolean; data?: { url?: string }; message?: string }>(path);
  const url = response.data?.url;
  if (response.success === false || !url) {
    throw new Error(response.message || i18n.t('common:attachment.openFailed'));
  }
  return url;
}

export interface BusinessMediaLink {
  url?: string | null;
  error?: string | null;
}

export function getBusinessMediaLink(stored: string, signedLinks?: Record<string, BusinessMediaLink>): BusinessMediaLink {
  const link = signedLinks?.[stored];
  if (link) return link;
  const isPrivate = /^https:\/\/[^/]+\.oss-[a-z0-9-]+\.aliyuncs\.com\//i.test(stored)
    || /^[^:/]+\/(attachments|images|videos)\//.test(stored);
  return isPrivate ? { error: i18n.t('common:attachment.openFailed') } : { url: stored };
}
