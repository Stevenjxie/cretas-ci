import type { IntentExecuteResponse } from '@/api/smartbi/intent-chat';

export type AiTab = 'consult' | 'operate';

function unresolvedRead(response: IntentExecuteResponse): boolean {
  return response.intentRecognized === false && !response.intentCode && !response.kbOutcome &&
    response.aiMode !== 'WRITE' && !response.writeNotAllowed && !response.requiredPermission &&
    !response.confirmableAction && !response.clarificationQuestions?.length &&
    !response.suggestedActions?.some(action => action?.actionCode === 'SELECT_INTENT');
}

export function canContinueAfterMiss(response: IntentExecuteResponse): boolean {
  const status = response.status?.toUpperCase();
  return (status === 'NO_MATCH' || status === 'NOT_RECOGNIZED') &&
    !response.permissionDenialSource && unresolvedRead(response);
}

export function canContinueAfterPreflight(
  response: IntentExecuteResponse,
  context: { tab: AiTab; sourceBound: boolean; automaticSource: boolean },
): boolean {
  return context.tab === 'consult' && !context.sourceBound && context.automaticSource &&
    response.status?.toUpperCase() === 'PERMISSION_DENIED' && response.permissionDenialSource === 'PREFLIGHT' &&
    unresolvedRead(response);
}

export function chooseAiQueryRoute(input: {
  tab: AiTab;
  hasAnyWrite: boolean;
  sourceBound: boolean;
}): 'upload-analysis' | 'java-intent' {
  const operate = input.tab === 'operate' && input.hasAnyWrite;
  return input.sourceBound && !operate ? 'upload-analysis' : 'java-intent';
}
