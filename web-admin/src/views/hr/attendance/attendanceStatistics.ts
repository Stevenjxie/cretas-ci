/** 考勤汇总卡数据：后端 /timeclock/admin/statistics 的读数映射。 */
export interface AttendanceStatistics {
  totalRecords: number;
  normalCount: number;
  /** 「迟到/早退」卡：迟到 + 早退 两类记录之和（B527：之前只取迟到，早退被漏掉）。 */
  lateOrEarlyCount: number;
  absentCount: number;
}

export interface AttendanceStatisticsResponse {
  totalDays?: number | null;
  totalRecords?: number | null;
  normalDays?: number | null;
  normalCount?: number | null;
  lateDays?: number | null;
  lateCount?: number | null;
  earlyLeaveDays?: number | null;
  earlyLeaveCount?: number | null;
  absentDays?: number | null;
  absentCount?: number | null;
}

export function emptyAttendanceStatistics(): AttendanceStatistics {
  return { totalRecords: 0, normalCount: 0, lateOrEarlyCount: 0, absentCount: 0 };
}

export function mapAttendanceStatistics(data: AttendanceStatisticsResponse): AttendanceStatistics {
  const late = data.lateDays || data.lateCount || 0;
  const early = data.earlyLeaveDays || data.earlyLeaveCount || 0;
  return {
    totalRecords: data.totalDays || data.totalRecords || 0,
    normalCount: data.normalDays || data.normalCount || 0,
    lateOrEarlyCount: late + early,
    absentCount: data.absentDays || data.absentCount || 0,
  };
}
