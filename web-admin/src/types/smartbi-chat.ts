import type { WriteNotAllowed } from '@/api/smartbi/intent-chat';

export interface SectionPayload { sectionName: string; status: 'ok' | 'skipped' | 'failed'; data: Record<string, unknown>; warnings: string[]; fromCache: boolean; computedAtMs: number; }
export interface ChatAlert { level?: string; title?: string; detail?: string; }
export interface ChatTurn { id: string; role: 'user' | 'ai' | 'system'; content: string; timestamp: number; intentCode?: string; toolName?: string; skillName?: string; sections?: SectionPayload[]; followUpChips?: string[]; followUpActions?: Array<{ label: string; question: string }>; error?: string; charts?: unknown[]; alerts?: ChatAlert[]; source?: string; sourceQuery?: string; feedbackValue?: 1 | -1; feedbackPending?: boolean; writeNotAllowed?: WriteNotAllowed; }
export interface ChatQueryRequest { query: string; factoryId: string; userId: string; subSector?: string; uploadId?: string; sessionId?: string; ownerActionSessionId?: string; ownerActionScenario?: string; }
export interface ChatQueryResponse { success: boolean; intentCode: string | null; toolName?: string; skillName?: string; message?: string; sessionId?: string | null; javaSessionId?: string | null; ownerActionSessionId?: string | null; ownerActionScenario?: string | null; sections?: SectionPayload[]; followUpChips?: string[]; error?: string; }
