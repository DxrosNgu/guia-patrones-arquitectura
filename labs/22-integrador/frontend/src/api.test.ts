import { afterEach, describe, expect, it, vi } from 'vitest'
import { ApiError, call, explain } from './api'

function respond(status: number, body: unknown, headers: Record<string, string> = {}) {
  const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => new Response(body === null ? null : JSON.stringify(body), { status, headers }))
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

afterEach(() => vi.unstubAllGlobals())

describe('call', () => {
  it('sends the bearer token and returns the trace id and the remaining purchases', async () => {
    const fetchMock = respond(202, { id: 'o-1' }, { 'X-Trace-Id': 'abc', 'X-RateLimit-Remaining': '4' })
    const result = await call<{ id: string }>('/api/orders', { method: 'POST', body: { items: [] }, token: 't0k3n' })
    expect(result).toEqual({ data: { id: 'o-1' }, traceId: 'abc', rateLimitRemaining: 4 })
    const init = fetchMock.mock.calls[0][1]!
    expect(init.headers).toEqual({ 'Content-Type': 'application/json', Authorization: 'Bearer t0k3n' })
  })

  it('sends no Authorization header for public calls', async () => {
    const fetchMock = respond(200, [])
    await call('/api/catalog')
    expect(fetchMock.mock.calls[0][1]!.headers).toEqual({})
  })

  it('throws an ApiError that keeps the status and the trace id', async () => {
    respond(422, { detail: 'No existe el producto NOPE' }, { 'X-Trace-Id': 'def' })
    const error = await call('/api/orders', { method: 'POST', body: {} }).catch((e) => e)
    expect(error).toBeInstanceOf(ApiError)
    expect(error).toMatchObject({ status: 422, message: 'No existe el producto NOPE', traceId: 'def' })
  })

  it('copes with empty or non-JSON error bodies', async () => {
    respond(500, null)
    await expect(call('/api/history')).rejects.toMatchObject({ status: 500, message: 'Error HTTP 500' })
  })
})

describe('explain', () => {
  it('says which piece rejected the request', () => {
    expect(explain(403, null)).toMatch(/buyer.*gateway/)
    expect(explain(429, null)).toMatch(/5 de golpe/)
    expect(explain(401, null)).toMatch(/vuelve a entrar/)
  })
})
