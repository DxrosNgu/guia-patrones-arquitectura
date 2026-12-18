// Tipos y lógica de la tienda, sin React ni navegador: así se prueban con vitest en Node.

export interface Product {
  sku: string
  name: string
  price: number
}

export interface CartLine {
  sku: string
  name: string
  price: number
  quantity: number
}

/** Un pedido como lo ve el LADO DE LECTURA (history-api, MongoDB): ya resumido para listar. */
export interface HistoryOrder {
  id: string
  status: HistoryStatus
  summary: string
  total: number
  currency: string
  createdAt: string
  finishedAt?: string
  orderVersion: number
}

export type HistoryStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'CANCELLED' | 'EXPIRED'

export type SagaState =
  | 'RESERVING_STOCK' | 'CHARGING' | 'SCHEDULING_SHIPMENT' | 'COMPENSATING'
  | 'APPROVED' | 'REJECTED' | 'CANCELLED' | 'EXPIRED'

export interface TimelineEntry {
  id: number
  at: string
  eventType: string
  description: string
  applied: boolean
}

/** Un pedido como lo ve el LADO DE ESCRITURA (orders, Postgres): con la saga paso a paso. */
export interface OrderView {
  id: string
  customerId: string
  sagaState: SagaState
  pendingCompensations: string | null
  total: number
  currency: string
  items: { sku: string; name: string; quantity: number; unitPrice: number }[]
  timeline: TimelineEntry[] | null
}

// ── Carrito ───────────────────────────────────────────────────────────────

export function addToCart(cart: CartLine[], product: Product): CartLine[] {
  const line = cart.find((l) => l.sku === product.sku)
  if (line) return setQuantity(cart, product.sku, line.quantity + 1)
  return [...cart, { sku: product.sku, name: product.name, price: product.price, quantity: 1 }]
}

/** Cambia la cantidad de una línea; con 0 (o menos) la quita. */
export function setQuantity(cart: CartLine[], sku: string, quantity: number): CartLine[] {
  if (quantity <= 0) return cart.filter((l) => l.sku !== sku)
  return cart.map((l) => (l.sku === sku ? { ...l, quantity } : l))
}

export function cartTotal(cart: CartLine[]): number {
  return Math.round(cart.reduce((sum, l) => sum + l.price * l.quantity, 0) * 100) / 100
}

/**
 * El cuerpo de POST /api/orders: solo QUÉ y CUÁNTO.
 * Ni el precio ni el cliente viajan: el precio lo pone orders desde su catálogo y el cliente sale
 * del token. Si los mandara el navegador, cualquiera podría comprar a 0,01 o a nombre de otro.
 */
export function toOrderRequest(cart: CartLine[]) {
  return { items: cart.map((l) => ({ sku: l.sku, quantity: l.quantity })) }
}

// ── Identidad (solo para MOSTRAR: quien decide es el backend) ──────────────

/**
 * Lee los roles del realm del access token. La UI los usa para avisar ("no puedes comprar"),
 * nunca para proteger nada: un usuario puede editar este código en su navegador. El que decide
 * es el gateway (y orders), que verifican la firma del token.
 */
export function rolesOf(accessToken: string | undefined): string[] {
  const part = accessToken?.split('.')[1]
  if (!part) return []
  try {
    const base64 = part.replace(/-/g, '+').replace(/_/g, '/')
    const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))
    const payload = JSON.parse(new TextDecoder().decode(bytes))
    return payload?.realm_access?.roles ?? []
  } catch {
    return []
  }
}

// ── Estados ───────────────────────────────────────────────────────────────

export type Tone = 'neutral' | 'progress' | 'ok' | 'bad' | 'warn'

const HISTORY: Record<HistoryStatus, { label: string; tone: Tone }> = {
  PENDING: { label: 'En proceso', tone: 'progress' },
  APPROVED: { label: 'Aprobado', tone: 'ok' },
  REJECTED: { label: 'Rechazado', tone: 'bad' },
  CANCELLED: { label: 'Cancelado', tone: 'warn' },
  EXPIRED: { label: 'Expirado', tone: 'bad' },
}

const SAGA: Record<SagaState, { label: string; tone: Tone }> = {
  RESERVING_STOCK: { label: 'Reservando stock', tone: 'progress' },
  CHARGING: { label: 'Cobrando', tone: 'progress' },
  SCHEDULING_SHIPMENT: { label: 'Programando envío', tone: 'progress' },
  COMPENSATING: { label: 'Compensando', tone: 'warn' },
  APPROVED: { label: 'Aprobado', tone: 'ok' },
  REJECTED: { label: 'Rechazado', tone: 'bad' },
  CANCELLED: { label: 'Cancelado', tone: 'warn' },
  EXPIRED: { label: 'Expirado', tone: 'bad' },
}

export function historyStatusInfo(status: HistoryStatus) {
  return HISTORY[status] ?? { label: status, tone: 'neutral' as Tone }
}

export function sagaStateInfo(state: SagaState) {
  return SAGA[state] ?? { label: state, tone: 'neutral' as Tone }
}

export function isFinal(state: SagaState): boolean {
  return ['APPROVED', 'REJECTED', 'CANCELLED', 'EXPIRED'].includes(state)
}

export function isCancellable(state: SagaState): boolean {
  return state === 'RESERVING_STOCK' || state === 'CHARGING'
}

export type EntryKind = 'step' | 'compensation' | 'failure' | 'ignored' | 'timeout'

const COMPENSATIONS = ['StockReleased', 'PaymentRefunded']
const FAILURES = ['StockReservationFailed', 'PaymentFailed', 'ShipmentFailed', 'OrderCancelled',
  'SagaRejected', 'SagaCancelled', 'SagaExpired']

export function entryKind(entry: TimelineEntry): EntryKind {
  if (!entry.applied) return 'ignored'
  if (entry.eventType === 'Timeout') return 'timeout'
  if (COMPENSATIONS.includes(entry.eventType)) return 'compensation'
  if (FAILURES.includes(entry.eventType)) return 'failure'
  return 'step'
}

// ── Formato y enlaces ─────────────────────────────────────────────────────

export function money(amount: number, currency = 'PEN'): string {
  return new Intl.NumberFormat('es-PE', { style: 'currency', currency }).format(amount)
}

/** Enlace a Grafana → Explore → Tempo con la traza ya buscada (el traceId sale del header X-Trace-Id). */
export function traceUrl(grafanaUrl: string, traceId: string): string {
  const panes = {
    t: {
      datasource: 'tempo',
      queries: [{ refId: 'A', datasource: { type: 'tempo', uid: 'tempo' }, queryType: 'traceql', query: traceId }],
      range: { from: 'now-1h', to: 'now' },
    },
  }
  return `${grafanaUrl.replace(/\/$/, '')}/explore?schemaVersion=1&panes=${encodeURIComponent(JSON.stringify(panes))}`
}
