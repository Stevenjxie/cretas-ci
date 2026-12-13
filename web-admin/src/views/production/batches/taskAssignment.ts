import { useT } from '@/i18n-pilot/useT';
import type { WorkProcessTaskItem } from '@/api/processProduction';

const { t } = useT();

export const TERMINAL_TASK_STATUSES = ['COMPLETED', 'SKIPPED', 'CANCELLED'] as const;

export function taskAssignmentDisabledReason(status: string | null | undefined): string | null {
  const normalized = String(status || '').toUpperCase();
  if (normalized === 'COMPLETED') return t('production.assignment.completed');
  if (normalized === 'SKIPPED') return t('production.assignment.skipped');
  if (normalized === 'CANCELLED') return t('production.assignment.cancelled');
  return null;
}

export interface AssignmentFailure {
  taskId: number;
  processOrder: number;
  processName: string;
  reason: string;
}

export interface AssignmentResult {
  succeeded: WorkProcessTaskItem[];
  failed: AssignmentFailure[];
  refreshedTasks: WorkProcessTaskItem[] | null;
}

interface ApiResult<T> {
  success: boolean;
  data?: T;
  message?: string;
}

interface AssignTasksOptions {
  tasks: WorkProcessTaskItem[];
  assignedTo: number | null;
  updateTask: (
    taskId: number,
    payload: { assignedTo?: number; clearAssignee?: true },
  ) => Promise<ApiResult<WorkProcessTaskItem>>;
  reloadTasks: () => Promise<ApiResult<WorkProcessTaskItem[]>>;
}

function taskName(task: WorkProcessTaskItem) {
  return task.processName || t('production.assignment.step', [task.processOrder]);
}

function failureFor(task: WorkProcessTaskItem, reason: string): AssignmentFailure {
  return {
    taskId: task.id,
    processOrder: task.processOrder,
    processName: taskName(task),
    reason,
  };
}

function errorMessage(error: unknown) {
  return error instanceof Error && error.message ? error.message : t('production.assignment.requestFailed');
}

/**
 * 逐道保存，再用批次任务列表做一次服务端回读。
 *
 * 后端目前没有批量事务端点，所以半成功是合法运行态。调用方必须把 failed 明细展示给用户，
 * 不能用一个“批量成功” toast 把已经写入和没有写入的工序混在一起。
 */
export async function assignTasksWithReadback(options: AssignTasksOptions): Promise<AssignmentResult> {
  const succeeded: WorkProcessTaskItem[] = [];
  const failed: AssignmentFailure[] = [];
  const expectedAssignee = options.assignedTo;

  for (const task of options.tasks) {
    const disabledReason = taskAssignmentDisabledReason(task.status);
    if (disabledReason) {
      failed.push(failureFor(task, disabledReason));
      continue;
    }

    try {
      const response = await options.updateTask(
        task.id,
        expectedAssignee == null ? { clearAssignee: true } : { assignedTo: expectedAssignee },
      );
      if (!response.success || !response.data) {
        failed.push(failureFor(task, response.message || t('production.assignment.saveFailed')));
        continue;
      }
      if ((response.data.assignedTo ?? null) !== expectedAssignee) {
        failed.push(failureFor(task, t('production.assignment.wrongOperator')));
        continue;
      }
      succeeded.push(task);
    } catch (error) {
      failed.push(failureFor(task, errorMessage(error)));
    }
  }

  if (succeeded.length === 0) {
    return { succeeded, failed, refreshedTasks: null };
  }

  let refreshedTasks: WorkProcessTaskItem[] | null = null;
  try {
    const readback = await options.reloadTasks();
    if (!readback.success || !Array.isArray(readback.data)) {
      const reason = readback.message || t('production.assignment.readFailed');
      failed.push(...succeeded.map((task) => failureFor(task, reason)));
      succeeded.splice(0, succeeded.length);
    } else {
      refreshedTasks = readback.data;
      const byId = new Map(refreshedTasks.map((task) => [task.id, task]));
      for (let index = succeeded.length - 1; index >= 0; index -= 1) {
        const task = succeeded[index];
        const actual = byId.get(task.id);
        if (!actual || (actual.assignedTo ?? null) !== expectedAssignee) {
          failed.push(failureFor(task, t('production.assignment.mismatch')));
          succeeded.splice(index, 1);
        }
      }
    }
  } catch (error) {
    const reason = t('production.assignment.readError', [errorMessage(error)]);
    failed.push(...succeeded.map((task) => failureFor(task, reason)));
    succeeded.splice(0, succeeded.length);
  }

  return { succeeded, failed, refreshedTasks };
}
