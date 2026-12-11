import { describe, expect, it } from 'vitest'
import { formatLocalizedNumber } from '../format-number'

describe('formatLocalizedNumber deterministic compact units', () => {
  it.each([
    [0, 'en-US', '0'],
    [0, 'it-IT', '0'],
    [999, 'en-US', '999'],
    [9999, 'en-US', '10K'],
    [9999, 'it-IT', '10 mila'],
    [10000, 'en-US', '10K'],
    [10000, 'it-IT', '10 mila'],
    [141000, 'en-US', '141K'],
    [141000, 'it-IT', '141 mila'],
    [950.56, 'it-IT', '950,6'],
    [1500, 'it-IT', '1,5 mila'],
    [1000000, 'en-US', '1M'],
    [1000000, 'it-IT', '1 Mln'],
    [2500000000, 'it-IT', '2,5 Mld'],
    [2500000000, 'en-US', '2.5B'],
    [999950, 'en-US', '1M'],
    [-141000, 'en-US', '-141K'],
    [-1500, 'it-IT', '-1,5 mila'],
    [-0.04, 'en-US', '0'],
  ])('%s %s -> %s', (value, locale, expected) => {
    expect(formatLocalizedNumber(value, 1, locale)).toBe(expected)
  })

  it('keeps zh and empty handling', () => {
    expect(formatLocalizedNumber(141000, 1, 'zh-CN')).toBe('14.1万')
    expect(formatLocalizedNumber(null, 1, 'en-US')).toBe('--')
    expect(formatLocalizedNumber(Number.NaN, 1, 'it-IT')).toBe('--')
  })
})
