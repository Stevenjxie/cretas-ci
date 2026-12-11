import { getPythonAuthHeaders, PYTHON_SMARTBI_URL } from './common';

/**
 * B335: ask-data answer read-back. The server binds every read/write to the
 * JWT's factory + user and the given session; a session of another identity
 * reads as 404 ("empty"). Amounts are re-masked server-side by the caller's
 * current price permission (priceMasked=true when anything was masked).
 */
export interface StoredAskMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  timestamp?: string;
  priceMasked?: boolean;
  [key: string]: unknown;
}

export type AskHistoryRead =
  | { status: 'ok'; messages: StoredAskMessage[]; priceMasked: boolean }
  | { status: 'empty' }
  | { status: 'error' };

const base = (sessionId: string) =>
  `${PYTHON_SMARTBI_URL}/api/smartbi/ask-history/${encodeURIComponent(sessionId)}`;

export async function readAskHistory(sessionId: string, signal?: AbortSignal): Promise<AskHistoryRead> {
  try {
    const response = await fetch(base(sessionId), {
      method: 'GET',
      credentials: 'include',
      headers: await getPythonAuthHeaders(),
      signal,
    });
    if (response.status === 404) return { status: 'empty' };
    if (!response.ok) return { status: 'error' };
    const body = await response.json();
    const messages = body?.data?.messages;
    if (body?.success !== true || !Array.isArray(messages)) return { status: 'error' };
    return { status: 'ok', messages: messages as StoredAskMessage[], priceMasked: body.data.priceMasked === true };
  } catch {
    return { status: 'error' };
  }
}

export async function saveAskHistoryMessage(
  sessionId: string,
  seq: number,
  message: StoredAskMessage,
): Promise<boolean> {
  try {
    const body = JSON.stringify({ seq, message });
    const response = await fetch(`${base(sessionId)}/messages/${encodeURIComponent(message.id)}`, {
      method: 'PUT',
      credentials: 'include',
      headers: await getPythonAuthHeaders(),
      body,
      // Survive a page refresh right after the answer finished (keepalive caps bodies at 64 KB).
      keepalive: body.length < 60_000,
    });
    return response.ok;
  } catch {
    return false;
  }
}
