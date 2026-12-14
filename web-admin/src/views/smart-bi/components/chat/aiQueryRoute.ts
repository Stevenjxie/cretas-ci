import type { IntentExecuteResponse } from '@/api/smartbi/intent-chat';

export type AiTab = 'consult' | 'operate';

export function canContinueAfterPreflight(
  response: IntentExecuteResponse,
  context: { tab: AiTab; sourceBound: boolean; automaticSource: boolean },
): boolean {
  return context.tab === 'consult' && !context.sourceBound && context.automaticSource &&
    response.status?.toUpperCase() === 'PERMISSION_DENIED' && response.permissionDenialSource === 'PREFLIGHT' &&
    response.intentRecognized === false && !response.intentCode && !response.kbOutcome &&
    response.aiMode !== 'WRITE' && !response.writeNotAllowed && !response.requiredPermission;
}

export function chooseAiQueryRoute(input: {
  tab: AiTab;
  hasAnyWrite: boolean;
  sourceBound: boolean;
}): 'upload-analysis' | 'java-intent' {
  const operate = input.tab === 'operate' && input.hasAnyWrite;
  return input.sourceBound && !operate ? 'upload-analysis' : 'java-intent';
}
