import type { StoredAskMessage } from '@/api/smartbi/askHistory';

/**
 * B335: which rendered fields of an ask-data message survive a refresh.
 * Text, chart blocks, table, cache token (cache-tier feedback) and feedback
 * state are kept; transient UI state (loading, pending, requests, pagination,
 * download handles) is not.
 */
export const STORED_MESSAGE_KEYS = [
  'query', 'origQuery', 'source', 'templateCode', 'logId', 'cacheToken',
  'feedbackTarget', 'feedbackValue', 'incompleteAnswer', 'incompleteReason', 'warning',
  'autoSourceLabel', 'autoSourceUploadId', 'sourceUploadId', 'chartConfig', 'charts',
  'blockCharts', 'blocks', 'table', 'insights',
] as const;

export interface PersistableMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  timestamp: Date;
  loading?: boolean;
  streaming?: boolean;
  feedbackPending?: boolean;
}

const FEEDBACK_KEYS = ['feedbackTarget', 'feedbackValue'] as const;

/** Null when the message is not a finished turn worth restoring. */
export function toStoredMessage(message: PersistableMessage): StoredAskMessage | null {
  if (message.id === 'welcome' || message.loading || message.streaming || message.feedbackPending) return null;
  if (!message.content && message.role === 'user') return null;
  const source = message as unknown as Record<string, unknown>;
  if (source.priceMasked === true) {
    // Read back with amounts hidden: what is on screen is not the stored answer, so it is
    // never written back. Only the feedback state goes to the server (it updates that field alone).
    const feedback: StoredAskMessage = { id: message.id, role: message.role, content: '', priceMasked: true };
    for (const key of FEEDBACK_KEYS) {
      const value = source[key];
      if (value !== undefined && value !== null) feedback[key] = value;
    }
    return feedback;
  }
  const stored: StoredAskMessage = {
    id: message.id,
    role: message.role,
    content: message.content ?? '',
    timestamp: message.timestamp instanceof Date ? message.timestamp.toISOString() : undefined,
  };
  for (const key of STORED_MESSAGE_KEYS) {
    const value = source[key];
    if (value !== undefined && value !== null) stored[key] = value;
  }
  return stored;
}

export function storedSignature(message: StoredAskMessage): string {
  return JSON.stringify(message);
}

/** Restored fields for a ChatMessage; drops anything not on the allow-list. */
export function fromStoredMessage(stored: StoredAskMessage): Record<string, unknown> & PersistableMessage {
  const restored: Record<string, unknown> = {};
  for (const key of STORED_MESSAGE_KEYS) {
    if (stored[key] !== undefined && stored[key] !== null) restored[key] = stored[key];
  }
  const time = stored.timestamp ? new Date(stored.timestamp) : new Date();
  return {
    ...restored,
    ...(stored.priceMasked === true ? { priceMasked: true } : {}),
    id: String(stored.id),
    role: stored.role === 'user' ? 'user' : 'assistant',
    content: typeof stored.content === 'string' ? stored.content : '',
    timestamp: Number.isNaN(time.getTime()) ? new Date() : time,
  };
}
