import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import type { VisionDraft, VisionStage, VisionTaskSpec, VisionTemplate } from '@/api/visionTraining';

export const stageLabels: Record<VisionStage, string> = {
  get preview() { return t('quality.vision.confirmCheckDetails'); },
  get collect() { return t('quality.vision.collectOnSitePhotos'); },
  get dataset() { return t('quality.vision.confirmPhotosAndAnnotations'); },
  get train() { return t('quality.vision.trainModel'); },
  get evaluate() { return t('quality.vision.evaluateRecognition'); },
  get independent_acceptance() { return t('quality.vision.testWithNewFactoryPhotos'); },
  get enable() { return t('quality.vision.confirmActivation'); },
};
export const actionLabels: Partial<Record<VisionStage, string>> = {
  get collect() { return t('quality.vision.startCollectingPhotos'); },
  get dataset() { return t('quality.vision.confirmPhotosAndAnnotations'); },
  get train() { return t('quality.vision.startTraining'); },
  get evaluate() { return t('quality.vision.evaluateRecognition'); },
};
const titles: Record<string, string> = {
  get 'generic-packaging-detection'() { return t('quality.vision.missingPackagingComponents'); },
  get 'generic-packaging-ocr'() { return t('quality.vision.packagingTextAccuracy'); },
  get 'liushanmen-tray'() { return t('quality.vision.trayLabelCheckFactoryOnly'); },
};
export function templateName(template?: VisionTemplate): string {
  if (!template) return t('quality.vision.chooseACheck');
  return titles[template.template_id] || (/\p{Script=Han}/u.test(template.title) ? template.title : t('quality.vision.factoryPackagingCheck'));
}
export function templateHint(template: VisionTemplate): string {
  if (template.scope === 'specialized') return t('quality.vision.onlyForThisFactorySConfigured');
  return template.ocr_rules_required ? t('quality.vision.checkPackagingTextAgainstFactoryRequirements') : t('quality.vision.checkForMissingPackagingOrComponents');
}
export function businessValue(value: string, subject: string): string {
  // Stored names are never translated speculatively or rewritten.
  return /\p{Script=Han}/u.test(value) ? value : t('quality.vision.recorded', { v0: subject });
}
export function businessScope(values: string[], subject: string): string {
  return values.every(value => /\p{Script=Han}/u.test(value)) ? values.join('、') : t('quality.vision.linkedTypesOf', { v0: values.length, v1: subject });
}
export function projectLabel(draft: VisionDraft, index: number): string {
  const place = /\p{Script=Han}/u.test(draft.spec.workstation_id) ? ` · ${draft.spec.workstation_id}` : '';
  return t('quality.vision.check', { v0: index + 1, v1: templateName(draft.template), v2: place });
}
export function friendlyReason(reason: string): string {
  if (/\p{Script=Han}/u.test(reason)) return reason;
  if (/no asset receipts|missing.*(?:asset|receipt)/i.test(reason)) return t('quality.vision.prepareMissingFactoryPhotosTrainingResults');
  if (/enablement.*independent acceptance|independent acceptance.*(?:missing|passes|pending)/i.test(reason)) return t('quality.vision.activationBlockedUntilTheTrialWith');
  if (/not registered|no.*(?:runner|adapter|recipe)|recipe.*(?:unavailable|binding)/i.test(reason)) return t('quality.vision.factorySettingsAreDisconnectedAskSupport');
  if (/hash|identity|scope|mismatch/i.test(reason)) return t('quality.vision.executionRecordsDoNotMatchThis');
  return t('quality.vision.cannotContinueAskSupportToCheck');
}
export function friendlyError(error: string): string {
  return /\p{Script=Han}/u.test(error) ? error : t('quality.vision.inspectionRequestIncompleteYourEntriesAre');
}
export function newSettingReferences(): Pick<VisionTaskSpec, 'data_version' | 'recipe_version' | 'human_standard_version' | 'independent_acceptance_version' | 'ocr_rules_version'> {
  // Proposal references are not evidence of real data or acceptance.
  const revision = `setup-${Date.now()}-${crypto.randomUUID().slice(0, 8)}`;
  return { data_version: revision, recipe_version: revision, human_standard_version: revision,
    independent_acceptance_version: revision, ocr_rules_version: null };
}
