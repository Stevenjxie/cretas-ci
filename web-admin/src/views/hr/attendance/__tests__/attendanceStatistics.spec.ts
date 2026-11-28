import { describe, expect, it } from 'vitest';
import { mapAttendanceStatistics } from '../attendanceStatistics';

describe('mapAttendanceStatistics (B527)', () => {
  it('counts early leaves in the 迟到/早退 card', () => {
    // LSMDEMO 实读：528 = 515 正常 + 6 迟到 + 7 早退
    const stats = mapAttendanceStatistics({
      totalRecords: 528, normalCount: 515, lateCount: 6, earlyLeaveCount: 7, absentCount: 0,
    });
    expect(stats.lateOrEarlyCount).toBe(13);
    expect(stats.normalCount + stats.lateOrEarlyCount + stats.absentCount).toBe(stats.totalRecords);
  });

  it('accepts the *Days field names too', () => {
    expect(mapAttendanceStatistics({ lateDays: 2, earlyLeaveDays: 3 }).lateOrEarlyCount).toBe(5);
  });
});
