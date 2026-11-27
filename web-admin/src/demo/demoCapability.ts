import { shallowRef } from 'vue'
import type { AxiosRequestConfig } from 'axios'

export interface DemoActor {
  factoryId: string
  actorId: number
}

interface DemoCapability extends DemoActor {
  canStart: boolean
  canRecover: boolean
}

export const demoCapability = shallowRef<DemoCapability | null>(null)

export function demoActor(factoryId: unknown, actorId: unknown): DemoActor | null {
  if (typeof factoryId !== 'string' || !/^[A-Z][A-Z0-9_]{0,31}$/.test(factoryId)
    || !Number.isSafeInteger(Number(actorId)) || Number(actorId) <= 0) return null
  return { factoryId, actorId: Number(actorId) }
}

export function sameDemoActor(left: DemoActor | null, right: DemoActor | null): boolean {
  return left !== null && right !== null && left.factoryId === right.factoryId && left.actorId === right.actorId
}

export function canStartDemo(factoryId: unknown, actorId: unknown, role: string): boolean {
  const capability = demoCapability.value
  return capability?.canStart === true && role === 'factory_super_admin'
    && sameDemoActor(capability, demoActor(factoryId, actorId))
}

export function canRecoverDemo(owner: DemoActor | null): boolean {
  const capability = demoCapability.value
  return capability?.canRecover === true && sameDemoActor(capability, owner)
}

export async function readDemoCapability(
  client: { get(path: string, options: AxiosRequestConfig & { _silent: boolean }): Promise<unknown> },
  owner: DemoActor,
): Promise<DemoCapability & { hasActiveSession: boolean }> {
  const response = await client.get(`/${owner.factoryId}/demo-sandbox/capability`, { _silent: true }) as {
    success?: boolean
    data?: { canStart?: unknown; canRecover?: unknown; hasActiveSession?: unknown }
  } | null
  if (response?.success !== true || typeof response.data?.canStart !== 'boolean'
    || typeof response.data.canRecover !== 'boolean' || typeof response.data.hasActiveSession !== 'boolean'
    || ((response.data.canStart || response.data.hasActiveSession) && !response.data.canRecover)) {
    throw new Error('无法核对演示权限')
  }
  const { canStart, canRecover, hasActiveSession } = response.data
  return { ...owner, canStart, canRecover, hasActiveSession }
}
