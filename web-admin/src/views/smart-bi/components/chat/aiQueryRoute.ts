export type AiTab = 'consult' | 'operate';

export function chooseAiQueryRoute(input: {
  tab: AiTab;
  hasAnyWrite: boolean;
  sourceBound: boolean;
}): 'upload-analysis' | 'java-intent' {
  const operate = input.tab === 'operate' && input.hasAnyWrite;
  return input.sourceBound && !operate ? 'upload-analysis' : 'java-intent';
}
