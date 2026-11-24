/**
 * Workflow visualizer types — must stay in sync with
 * `frontend/CretasFoodTrace/src/types/workflow.ts` and the
 * backend `WorkflowStatsController` response.
 */

import { useT } from '@/i18n-pilot/useT';

export type WorkflowNodeStatus = 'PENDING' | 'IN_PROGRESS' | 'DONE';

export type WorkflowModule =
  | 'sales'
  | 'purchase'
  | 'production'
  | 'finance'
  | 'inventory';

export interface WorkflowNode {
  id: string;
  label: string;
  status: WorkflowNodeStatus;
  count: number;
}

export interface WorkflowStatsPayload {
  module: WorkflowModule | string;
  nodes: WorkflowNode[];
  lastRefreshedAt: string;
}

export interface WorkflowAIEntryContext {
  module: WorkflowModule | string;
  node?: string;
  factoryId?: string;
}

/**
 * FU Chat 3 — bucket→status filter mapping (2026-05-16).
 *
 * Mirrors `frontend/CretasFoodTrace/src/types/workflow.ts` BUCKET_PRIMARY_STATUS.
 *
 * Workflow node id (pending/in_progress/done) 是 bucket — 后端将多个 status enum
 * 值归入同一 bucket. List view filter 是单值 statusFilter, 没法表达多状态.
 *
 * 此 map: bucket → **该 bucket 内的代表性 status enum 值** (lossy 单值).
 * 调用方拿到后 set statusFilter + 刷新 list. 用户看到子集 — 想看完整 bucket 时
 * 可以打开 status 下拉切其他值. UI 应该 toast 提示这是 lossy 子集.
 *
 * 这是临时方案; 后端列表 endpoint 加 ?statusIn=A,B,C 多值参数后可以淘汰.
 */
export const BUCKET_PRIMARY_STATUS: Record<WorkflowModule, Record<string, string>> = {
  sales: {
    pending: 'PENDING_FINANCE_REVIEW',
    in_progress: 'PROCESSING',
    done: 'COMPLETED',
  },
  purchase: {
    pending: 'PENDING_FINANCE_REVIEW',
    in_progress: 'PARTIAL_RECEIVED',
    done: 'COMPLETED',
  },
  production: {
    pending: 'PENDING',
    in_progress: 'IN_PROGRESS',
    done: 'COMPLETED',
  },
  finance: {
    // Invoice 视角: REQUESTED/APPROVED/ISSUED. Backend done 复合 Payment.VERIFIED,
    // 但 invoice list 不能筛 payment 状态 — done 暂取 ISSUED.
    pending: 'REQUESTED',
    in_progress: 'ISSUED',
    done: 'ISSUED',
  },
  inventory: {
    // MaterialBatchStatus: pending=异常(取 EXPIRED 最 urgent) / in_progress=活动(取 INSPECTING) / done=可用(取 AVAILABLE)
    pending: 'EXPIRED',
    in_progress: 'INSPECTING',
    done: 'AVAILABLE',
  },
};

const orderBucketKeys = {
  pending: 'list-ui.workflow.pending-review',
  in_progress: 'list-ui.workflow.in-progress',
  done: 'list-ui.workflow.done',
};

const bucketLabelKeys: Record<WorkflowModule, Readonly<Record<string, string>>> = {
  sales: orderBucketKeys,
  purchase: orderBucketKeys,
  production: { ...orderBucketKeys, pending: 'list-ui.workflow.pending-production' },
  finance: {
    pending: 'list-ui.workflow.pending-invoice',
    in_progress: 'list-ui.workflow.pending-payment',
    done: 'list-ui.workflow.paid',
  },
  inventory: {
    pending: 'list-ui.workflow.needs-attention',
    in_progress: 'list-ui.workflow.in-use',
    done: 'list-ui.workflow.available',
  },
};

/**
 * Lookup bucket → primary status enum value. 未知 module/bucket 返回 empty string.
 */
export function getBucketPrimaryStatus(
  module: WorkflowModule | string,
  bucket: string,
): string {
  const moduleMap = BUCKET_PRIMARY_STATUS[module as WorkflowModule];
  if (!moduleMap) return '';
  return moduleMap[bucket] ?? '';
}

export function getBucketLabel(module: WorkflowModule, bucket: string, fallback = bucket): string {
  const keys = bucketLabelKeys[module];
  return Object.hasOwn(keys, bucket) ? useT().t(keys[bucket]) : fallback;
}
