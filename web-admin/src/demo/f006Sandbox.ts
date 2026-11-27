import { shallowRef } from 'vue'
import { demoActor, sameDemoActor, type DemoActor } from './demoCapability'

export const SANDBOX_STORAGE_KEY = 'cretas:f006:sandbox:v1'
export const SANDBOX_FLOW_STORAGE_KEY = 'cretas:f006:sandbox-flow:v1'
export type SandboxStatus = 'PREPARING' | 'READY' | 'ENDING' | 'ENDED' | 'FAILED' | 'VERIFYING'
export interface SandboxSession { sessionId: string; actor?: number; factoryId?: string; status: SandboxStatus; generation?: string | number; message?: string }
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
const statuses = new Set<SandboxStatus>(['PREPARING', 'READY', 'ENDING', 'ENDED', 'FAILED', 'VERIFYING'])
function sessionOwner(session: SandboxSession | null | undefined): DemoActor | null {
  return demoActor(session?.factoryId, session?.actor)
}
function storageKey(owner: DemoActor): string {
  return `${SANDBOX_STORAGE_KEY}:${owner.factoryId}:${owner.actorId}`
}
function restore(owner: DemoActor | null = null): SandboxSession | null {
  if (typeof localStorage === 'undefined') return null
  const scoped = owner && localStorage.getItem(storageKey(owner))
  const raw = scoped || localStorage.getItem(SANDBOX_STORAGE_KEY)
  if (!raw) return null
  try {
    const saved = JSON.parse(raw) as SandboxSession
    if (!UUID.test(saved.sessionId) || !statuses.has(saved.status)) throw new Error('invalid')
    const savedOwner = sessionOwner(saved)
    if (owner && (saved.actor !== owner.actorId || (savedOwner && !sameDemoActor(owner, savedOwner)))) return null
    return { ...saved, factoryId: saved.factoryId || owner?.factoryId, status: 'VERIFYING' }
  } catch {
    if (owner && !scoped) return null
    return { sessionId: '', factoryId: owner?.factoryId, actor: owner?.actorId, status: 'VERIFYING', message: '正在向服务端恢复演示会话' }
  }
}
export const sandboxSession = shallowRef<SandboxSession | null>(restore())
export function updateSandboxSession(session: SandboxSession, serverRecovery = false): void {
  const owner = sessionOwner(session)
  if (!owner || !UUID.test(session.sessionId) || !statuses.has(session.status)) throw new Error('沙盒返回了无效会话')
  if (!serverRecovery && sandboxSession.value?.sessionId && sandboxSession.value.sessionId !== session.sessionId) throw new Error('上一轮演示尚未结束')
  // A storage failure must never leave the browser in production mode after server creation.
  if (currentTokenOwnsSandbox(session) === false) {
    localStorage.setItem(storageKey(owner), JSON.stringify(session))
    throw new Error('登录身份已变化，已忽略旧演示会话')
  }
  sandboxSession.value = session
  localStorage.setItem(storageKey(owner), JSON.stringify(session))
}
export function selectSandboxActor(actorId: unknown, factoryId: unknown): void {
  const owner = demoActor(factoryId, actorId)
  if (!sameDemoActor(sessionOwner(sandboxSession.value), owner)) sandboxSession.value = owner ? restore(owner) : null
}
export function clearEndedSandbox(): void {
  if (sandboxSession.value?.status !== 'ENDED') throw new Error('服务端尚未确认清理完成')
  removeStoredSession(sessionOwner(sandboxSession.value))
  sessionStorage.removeItem(SANDBOX_FLOW_STORAGE_KEY)
  sandboxSession.value = null
}

function removeStoredSession(owner: DemoActor | null): void {
  if (owner) localStorage.removeItem(storageKey(owner))
  const legacy = localStorage.getItem(SANDBOX_STORAGE_KEY)
  if (!legacy) return
  try {
    const saved = JSON.parse(legacy) as SandboxSession
    if (owner && saved.actor !== owner.actorId) return
  } catch { /* A verified no-session result can remove malformed legacy state. */ }
  localStorage.removeItem(SANDBOX_STORAGE_KEY)
}

export function ownsSandboxStorageKey(key: string | null): boolean {
  const owner = tokenActor() || sessionOwner(sandboxSession.value)
  return key === SANDBOX_STORAGE_KEY || (owner !== null && key === storageKey(owner))
}

function tokenActor(): DemoActor | null {
  // A newly signed-in account can issue bootstrap requests before AppLayout mounts.
  // This only selects a client context; the server verifies JWT signatures and session ownership.
  const token = typeof localStorage === 'undefined' ? null : localStorage.getItem('cretas_access_token')
  if (token) {
    try {
      const payload = token.split('.')[1]
      const claims = JSON.parse(atob(payload.replace(/-/g, '+').replace(/_/g, '/'))) as { userId?: number; factoryId?: string }
      return demoActor(claims.factoryId, claims.userId)
    } catch { /* An unverifiable client context keeps the isolation closed. */ }
  }
  return null
}

export function currentTokenOwnsSandbox(session = sandboxSession.value): boolean | undefined {
  const actor = tokenActor()
  if (!actor || !session?.actor) return undefined
  if (!session.factoryId) return actor.actorId === session.actor
  return sameDemoActor(actor, sessionOwner(session))
}
/** Resolve every API request against the active run; an unavailable run never falls back. */
export function sandboxRequestUrl(raw: string, method = 'GET', session = sandboxSession.value): string {
  if (!session || currentTokenOwnsSandbox(session) === false) return raw
  const url = new URL(raw, typeof location === 'undefined' ? 'http://localhost' : location.origin)
  const expectedOrigin = typeof location === 'undefined' ? 'http://localhost' : location.origin
  if (url.origin !== expectedOrigin) throw new Error('隔离演示禁止向外部地址发送请求')
  const path = url.pathname
  if (/^\/api\/mobile\/auth\/(?:me|refresh|logout|unified-login|login)$/.test(path)) return raw
  const owner = sessionOwner(session) || tokenActor()
  const prefix = owner ? `/api/mobile/${owner.factoryId}` : null
  if (prefix && (path === `${prefix}/demo-sandbox/capability` || path === `${prefix}/demo-sandbox/active-session`
      || path === `${prefix}/demo-sandbox/sessions` || path.startsWith(`${prefix}/demo-sandbox/sessions/`))) return raw
  // These two exact reads describe the current actor's authorization, not ERP
  // records. The route guard needs them even while the data slot is preparing.
  if (owner && method.toUpperCase() === 'GET' && (path === `${prefix}/permissions/current` || path === `${prefix}/canvas/user-module-access/${owner.actorId}`)) return raw
  // This exact handler only returns suggested field values. It never dispatches ERP tools.
  // Keep model access on the authenticated main service; submitting the filled form stays isolated.
  if (path === `${prefix}/form-assistant/parse` && method.toUpperCase() === 'POST') {
    if (session.status !== 'READY') throw new Error('沙盒尚未就绪，请稍后再使用 AI 填写')
    return raw
  }
  // Tenant-neutral bootstrap reads are required to keep the navigation available.
  if (method.toUpperCase() === 'GET' && /^\/api\/mobile\/(?:auth|users\/me|system\/public-config)(?:\/|$)/.test(path)) return raw
  if (prefix && path.startsWith(prefix + '/')) {
    if (session.status !== 'READY') throw new Error(session.message || '演示沙盒尚未就绪，业务请求已暂停')
    if (!UUID.test(session.sessionId) || /%|\\|\/\.\.?\//.test(path)) throw new Error('无效的演示请求路径')
    url.pathname = `${prefix}/demo-sandbox/sessions/${session.sessionId}/proxy${path}`
    return url.origin === (typeof location === 'undefined' ? 'http://localhost' : location.origin)
      ? `${url.pathname}${url.search}` : url.href
  }
  throw new Error('隔离演示期间仅支持沙盒业务接口，请结束演示后使用其他功能')
}

export function isSandboxFileUrl(url: string, factoryId?: string): boolean {
  if (!factoryId) return false
  const prefix = `/${factoryId}/demo-sandbox-local-files/`
  return url.startsWith(prefix) && /^[A-Za-z0-9_-]+$/.test(url.slice(prefix.length))
}

export function requireSandboxReady(): SandboxSession {
  const current = sandboxSession.value
  if (!current || current.status !== 'READY') throw new Error('请先进入隔离演示沙盒')
  return current
}

interface SandboxClient {
  get(path: string): Promise<unknown>
  post(path: string): Promise<unknown>
  delete(path: string): Promise<unknown>
}
const endpoint = (owner: DemoActor) => `/${owner.factoryId}/demo-sandbox/sessions`
function sessionData(response: unknown, owner: DemoActor): SandboxSession {
  if (!response || typeof response !== 'object') throw new Error('沙盒未返回有效状态')
  const envelope = response as { success?: boolean; data?: unknown; message?: string }
  if (envelope.success === false) throw new Error(envelope.message || '沙盒操作失败')
  const value = (envelope.data ?? response) as SandboxSession
  if (!sameDemoActor(sessionOwner(value), owner) || !UUID.test(value.sessionId) || !statuses.has(value.status)) throw new Error('沙盒状态无效，已停止')
  return value
}
export async function refreshSandbox(client: SandboxClient): Promise<SandboxSession> {
  const current = sandboxSession.value
  const owner = sessionOwner(current)
  if (!current || !owner || !UUID.test(current.sessionId)) throw new Error('演示会话无效')
  const session = sessionData(await client.get(`${endpoint(owner)}/${current.sessionId}`), owner)
  updateSandboxSession(session)
  return session
}
export async function beginSandbox(client: SandboxClient, owner: DemoActor): Promise<SandboxSession> {
  if (sandboxSession.value) {
    if (!sameDemoActor(sessionOwner(sandboxSession.value), owner)) throw new Error('演示会话不属于当前账号')
    return refreshSandbox(client)
  }
  const session = sessionData(await client.post(endpoint(owner)), owner)
  updateSandboxSession(session)
  return session
}
export async function recoverActiveSandbox(client: SandboxClient, owner: DemoActor, stillCurrent: () => boolean = () => true): Promise<void> {
  const response = await client.get(`/${owner.factoryId}/demo-sandbox/active-session`)
  if (!stillCurrent()) throw new Error('登录身份已变化，已忽略旧演示会话')
  const envelope = response as { success?: boolean; data?: unknown; message?: string }
  if (!envelope || envelope.success !== true || !('data' in envelope)) throw new Error(envelope?.message || '无法核对演示状态')
  if (envelope.data != null) updateSandboxSession(sessionData(response, owner), true)
  else clearVerifiedInactiveSandbox(owner)
}
export function clearVerifiedInactiveSandbox(owner: DemoActor): void {
  // Only an explicit no-active-session response for this owner can release local state.
  if (!sandboxSession.value) return
  const currentOwner = sessionOwner(sandboxSession.value)
  if (currentOwner && !sameDemoActor(currentOwner, owner)) return
  removeStoredSession(owner)
  sandboxSession.value = null
}
export async function endSandbox(client: SandboxClient): Promise<SandboxSession> {
  const current = sandboxSession.value
  if (!current || !UUID.test(current.sessionId)) throw new Error('演示会话无效')
  const owner = sessionOwner(current)
  if (!owner) throw new Error('演示会话无效')
  // Block new requests before sending DELETE; preserve the isolation on any error.
  updateSandboxSession({ ...current, status: 'ENDING', message: '正在清理本轮数据' })
  try {
    const session = sessionData(await client.delete(`${endpoint(owner)}/${current.sessionId}`), owner)
    updateSandboxSession(session)
    return session
  } catch (error) {
    updateSandboxSession({ ...current, status: 'FAILED', message: '清理未确认完成，仍保持隔离；请重试结束演示' })
    throw error
  }
}
