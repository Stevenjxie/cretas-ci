import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, it } from 'vitest';
import { RECEIVING_TASK_PERMISSIONS } from '@/api/receivingAccess';

it('收货任务角标和今天页的权限码与 GET /tasks 的 ANY 注解一致', () => {
  const source = readFileSync(resolve(process.cwd(),
    '../backend/java/cretas-api/src/main/java/com/cretas/aims/controller/warehouse/WarehouseReceivingController.java'), 'utf8');
  const method = source.match(/@GetMapping\("\/tasks"\)([^{};]*?@RequirePermission\(([^)]*)\)[^;{}]*?public\s)/);
  expect(method).toBeTruthy();
  const annotation = method![2];
  expect(annotation).not.toMatch(/requireAll\s*=\s*true/);
  const codes = Array.from(annotation.matchAll(/"([^"]+)"/g), match => match[1]);
  expect([...RECEIVING_TASK_PERMISSIONS].sort()).toEqual(codes.sort());
});
