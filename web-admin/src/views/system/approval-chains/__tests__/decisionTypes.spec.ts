import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, it } from 'vitest'
import { DECISION_TYPES } from '@/api/approvalWorkflow'
import { i18n } from '@/i18n'
import { decisionTypeLabel } from '@/views/platform/approval-workflow-editor/decisionTypeLabel'

it('matches every ApprovalChainConfig.DecisionType exactly once', () => {
  const source = readFileSync(resolve(process.cwd(),
    '../backend/java/cretas-api/src/main/java/com/cretas/aims/entity/config/ApprovalChainConfig.java',
  ), 'utf8').replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, '')
  const body = source.match(/\benum\s+DecisionType\s*\{([^};]+)/)?.[1]
  if (!body) throw new Error('ApprovalChainConfig.DecisionType not found')
  const javaTypes = body.split(',').map(value => value.trim()).filter(Boolean)
  expect([...DECISION_TYPES].sort()).toEqual(javaTypes.sort())
})

it.each(['zh-CN', 'en-US', 'it-IT'])('uses localized production decision labels in %s', locale => {
  const previous = i18n.global.locale.value
  try {
    i18n.global.locale.value = locale
    for (const [type, key] of [
      ['SHORTAGE_DECISION', 'common.shortageDecision.name'],
      ['PRODUCTION_REPORT_CORRECTION_APPROVAL', 'common.productionReportCorrection.name'],
    ] as const) {
      expect(i18n.global.te(key, locale)).toBe(true)
      expect(decisionTypeLabel(type, 'fallback')).toBe(i18n.global.t(key))
    }
    expect(decisionTypeLabel('CUSTOM', 'fallback')).toBe('fallback')
  } finally {
    i18n.global.locale.value = previous
  }
})
