import { i18n } from '@/i18n'
import type { DecisionType } from '@/api/approvalWorkflow'

export function decisionTypeLabel(type: DecisionType, fallback: string): string {
  switch (type) {
    case 'SHORTAGE_DECISION':
      return i18n.global.t('common.shortageDecision.name')
    case 'PRODUCTION_REPORT_CORRECTION_APPROVAL':
      return i18n.global.t('common.productionReportCorrection.name')
    default:
      return fallback
  }
}
