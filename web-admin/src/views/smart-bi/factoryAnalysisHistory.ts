import type { StoredAskMessage } from '@/api/smartbi/askHistory';

/**
 * B335-FA: FactoryAnalysisChat answer read-back.
 *
 * A finished turn is stored as text plus one structured field, `factoryAnswer`,
 * holding the factory-analysis response as this user saw it. The server returns
 * it whole only while the reader still holds every price permission the writer
 * held; otherwise it is removed (`factoryAnswerRemoved`) and only masked text
 * comes back (`priceMasked`).
 */
export const FACTORY_ANALYSIS_SOURCE = 'factory-analysis';

export const FACTORY_ANSWER_KEYS = [
  'recommendations', 'facts', 'metadata', 'scopeKey', 'status', 'limitations',
  'sourceErrors', 'followUps', 'clarification', 'clarificationHasSubjects',
] as const;

export type FactoryHistoryEntry = 'main' | 'blacklake';

function scopePart(value: unknown): string {
  const normalized = value === null || value === undefined ? '' : String(value).trim();
  return normalized ? encodeURIComponent(normalized) : 'anon';
}

/** Separate from AIQuery's `smartbi.chatSessionId.*`; the Blacklake drawer and the main page never share a key. */
export function factoryAnalysisSessionKey(entry: FactoryHistoryEntry, factoryId: unknown, userId: unknown): string {
  return `smartbi.factoryAnalysisSessionId.${entry}.${scopePart(factoryId)}.${scopePart(userId)}`;
}

export interface FactoryHistoryTurn {
  id: string;
  role: 'user' | 'assistant';
  text: string;
  question?: string;
  loading?: boolean;
  cacheToken?: string;
  feedback?: 'sending' | 'sent' | 'error';
  status?: unknown;
  priceMasked?: boolean;
  permissionChanged?: boolean;
  [key: string]: unknown;
}

function copy<T>(value: T): T {
  return JSON.parse(JSON.stringify(value)) as T;
}

/** Null when the turn is not a finished turn worth restoring. */
export function toStoredTurn(turn: FactoryHistoryTurn): StoredAskMessage | null {
  if (turn.loading || turn.feedback === 'sending') return null;
  if (turn.role === 'user' && !turn.text) return null;
  // Error / expired answers have no status: nothing to restore.
  if (turn.role === 'assistant' && !turn.status && turn.priceMasked !== true) return null;
  const feedbackValue = turn.feedback === 'sent' ? -1 : undefined;
  if (turn.priceMasked === true) {
    // The masked read-back is not the stored answer: only feedback goes back (server updates that field alone).
    const masked: StoredAskMessage = { id: turn.id, role: turn.role, content: '', priceMasked: true };
    if (feedbackValue !== undefined) masked.feedbackValue = feedbackValue;
    return masked;
  }
  const stored: StoredAskMessage = { id: turn.id, role: turn.role, content: turn.text ?? '', source: FACTORY_ANALYSIS_SOURCE };
  if (turn.question) stored.query = turn.question;
  if (turn.role === 'user') return stored;
  if (turn.cacheToken) stored.cacheToken = turn.cacheToken;
  if (feedbackValue !== undefined) stored.feedbackValue = feedbackValue;
  const answer: Record<string, unknown> = {};
  for (const key of FACTORY_ANSWER_KEYS) {
    if (turn[key] !== undefined && turn[key] !== null) answer[key] = turn[key];
  }
  stored.factoryAnswer = copy(answer);
  return stored;
}

/** A restored turn; the structured answer is a copy so rendering never touches the stored version. */
export function fromStoredTurn(stored: StoredAskMessage): FactoryHistoryTurn {
  const turn: FactoryHistoryTurn = {
    id: String(stored.id),
    role: stored.role === 'user' ? 'user' : 'assistant',
    text: typeof stored.content === 'string' ? stored.content : '',
  };
  if (typeof stored.query === 'string') turn.question = stored.query;
  if (typeof stored.cacheToken === 'string') turn.cacheToken = stored.cacheToken;
  if (stored.feedbackValue === -1) turn.feedback = 'sent';
  if (stored.priceMasked === true) turn.priceMasked = true;
  if (stored.factoryAnswerRemoved === true) turn.permissionChanged = true;
  const answer = stored.factoryAnswer;
  if (turn.role === 'assistant' && !turn.permissionChanged && answer && typeof answer === 'object' && !Array.isArray(answer)) {
    const fields = copy(answer as Record<string, unknown>);
    for (const key of FACTORY_ANSWER_KEYS) {
      if (fields[key] !== undefined && fields[key] !== null) turn[key] = fields[key];
    }
  }
  return turn;
}

/**
 * What a restored turn writes back: the stored message as read, with only the
 * feedback overlaid. Rendering a restored chart can never cause a write.
 */
export function restoredWriteBack(stored: StoredAskMessage, turn: FactoryHistoryTurn): StoredAskMessage {
  if (stored.priceMasked === true) {
    const masked: StoredAskMessage = { id: stored.id, role: stored.role, content: '', priceMasked: true };
    if (turn.feedback === 'sent') masked.feedbackValue = -1;
    return masked;
  }
  const next: StoredAskMessage = { ...stored };
  delete next.feedbackValue;
  if (turn.feedback === 'sent') next.feedbackValue = -1;
  return next;
}
