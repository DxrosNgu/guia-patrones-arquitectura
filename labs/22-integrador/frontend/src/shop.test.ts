import { describe, expect, it } from 'vitest'
import {
  addToCart, cartTotal, entryKind, historyStatusInfo, isCancellable, isFinal, money, rolesOf, setQuantity,
  toOrderRequest, traceUrl, type Product, type TimelineEntry,
} from './shop'

const umbrella: Product = { sku: 'INV-001', name: 'Paraguas solar', price: 49.9 }
const mug: Product = { sku: 'INV-004', name: 'Taza que avisa cuando se enfría', price: 25.5 }

/** Un JWT sin firma válida: a la UI solo le importa el payload (la firma la verifica el backend). */
function jwt(payload: object): string {
  const encode = (o: object) => btoa(String.fromCharCode(...new TextEncoder().encode(JSON.stringify(o))))
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
  return `${encode({ alg: 'RS256' })}.${encode(payload)}.firma`
}

describe('cart', () => {
  it('adds a product once and then increases its quantity', () => {
    const cart = addToCart(addToCart(addToCart([], umbrella), mug), umbrella)
    expect(cart.map((l) => [l.sku, l.quantity])).toEqual([['INV-001', 2], ['INV-004', 1]])
  })

  it('removes a line when its quantity reaches zero', () => {
    const cart = setQuantity(addToCart([], umbrella), 'INV-001', 0)
    expect(cart).toEqual([])
  })

  it('totals without floating point noise', () => {
    const cart = setQuantity(addToCart(addToCart([], umbrella), mug), 'INV-001', 3)
    expect(cartTotal(cart)).toBe(175.2)
  })

  it('sends only sku and quantity: price and customer are decided by the server', () => {
    const body = toOrderRequest(addToCart([], umbrella))
    expect(body).toEqual({ items: [{ sku: 'INV-001', quantity: 1 }] })
    expect(JSON.stringify(body)).not.toMatch(/price|customer/i)
  })
})

describe('rolesOf', () => {
  it('reads the realm roles from the access token payload', () => {
    expect(rolesOf(jwt({ preferred_username: 'ana', realm_access: { roles: ['buyer', 'offline_access'] } })))
      .toContain('buyer')
  })

  it('handles UTF-8 claims (base64url, not plain base64)', () => {
    expect(rolesOf(jwt({ name: 'Begoña Muñoz ✓', realm_access: { roles: ['buyer'] } }))).toEqual(['buyer'])
  })

  it('returns no roles for a missing or malformed token', () => {
    expect(rolesOf(undefined)).toEqual([])
    expect(rolesOf('no-es-un-jwt')).toEqual([])
    expect(rolesOf(jwt({ preferred_username: 'beto' }))).toEqual([])
  })
})

describe('states', () => {
  const entry = (eventType: string, applied = true): TimelineEntry =>
    ({ id: 1, at: '2026-12-18T10:00:00Z', eventType, description: '', applied })

  it('only lets you cancel before the payment is confirmed', () => {
    expect(isCancellable('RESERVING_STOCK')).toBe(true)
    expect(isCancellable('CHARGING')).toBe(true)
    expect(isCancellable('SCHEDULING_SHIPMENT')).toBe(false)
    expect(isFinal('APPROVED') && isFinal('REJECTED') && !isFinal('COMPENSATING')).toBe(true)
  })

  it('labels the read side statuses, including unknown ones', () => {
    expect(historyStatusInfo('PENDING')).toEqual({ label: 'En proceso', tone: 'progress' })
    expect(historyStatusInfo('SOMETHING_NEW' as never).tone).toBe('neutral')
  })

  it('classifies timeline entries', () => {
    expect(entryKind(entry('StockReleased'))).toBe('compensation')
    expect(entryKind(entry('PaymentFailed'))).toBe('failure')
    expect(entryKind(entry('StockReserved'))).toBe('step')
    expect(entryKind(entry('StockReserved', false))).toBe('ignored')
  })
})

describe('formatting and links', () => {
  it('formats soles', () => {
    expect(money(49.9)).toMatch(/S\/\s?49\.90/)
  })

  it('opens Grafana Explore on Tempo with the trace id', () => {
    const url = new URL(traceUrl('http://localhost:3001/', 'd65f62f7cf57f8a1981e4a666feaa75b'))
    expect(url.origin + url.pathname).toBe('http://localhost:3001/explore')
    const panes = JSON.parse(url.searchParams.get('panes')!)
    expect(panes.t.queries[0]).toMatchObject({ datasource: { uid: 'tempo' }, query: 'd65f62f7cf57f8a1981e4a666feaa75b' })
  })
})
