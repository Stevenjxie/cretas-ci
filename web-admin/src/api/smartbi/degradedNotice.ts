export interface ReplyHealth {
  degraded?: boolean;
  degradedReason?: string;
  degradedNotice?: string;
}

/** Only the server's localized notice belongs in the chat, never the reason code. */
export function degradedNotice(reply?: ReplyHealth): string | undefined {
  return reply?.degraded === true && typeof reply.degradedNotice === 'string'
    ? reply.degradedNotice.trim() || undefined
    : undefined;
}
