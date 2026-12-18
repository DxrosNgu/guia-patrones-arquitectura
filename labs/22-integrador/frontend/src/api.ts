// Una sola puerta: todo va a /api/... del mismo origen. nginx lo pasa al gateway, que valida el
// token, aplica el límite de compras y enruta. El navegador no conoce ningún otro servicio.

export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
    readonly traceId: string | null,
  ) {
    super(message)
  }
}

export interface ApiResult<T> {
  data: T
  /** Correlation ID: con él encuentras en Grafana la traza y los logs de ESTA petición. */
  traceId: string | null
  /** Compras que te quedan antes del 429 (lo cuenta el rate limiter del gateway). */
  rateLimitRemaining: number | null
}

export interface CallOptions {
  method?: string
  body?: unknown
  token?: string
  signal?: AbortSignal
}

export async function call<T>(path: string, options: CallOptions = {}): Promise<ApiResult<T>> {
  const headers: Record<string, string> = {}
  if (options.body !== undefined) headers['Content-Type'] = 'application/json'
  // El access token viaja en CADA petición: el backend no guarda sesión (stateless).
  if (options.token) headers.Authorization = `Bearer ${options.token}`
  const response = await fetch(path, {
    method: options.method,
    headers,
    body: options.body === undefined ? undefined : JSON.stringify(options.body),
    signal: options.signal,
  })
  const text = await response.text()
  const data = parseJson(text)
  const traceId = response.headers.get('X-Trace-Id')
  if (!response.ok) throw new ApiError(response.status, explain(response.status, data), traceId)
  const remaining = response.headers.get('X-RateLimit-Remaining')
  return { data: data as T, traceId, rateLimitRemaining: remaining === null ? null : Number(remaining) }
}

function parseJson(text: string): unknown {
  if (!text) return null
  try {
    return JSON.parse(text)
  } catch {
    return null
  }
}

/** Traduce el código HTTP a algo que una persona entienda (y que explique qué pieza respondió). */
export function explain(status: number, body: unknown): string {
  const b = (body ?? {}) as { detail?: unknown; message?: unknown }
  const detail = b.detail ?? b.message
  switch (status) {
    case 401:
      return 'Tu sesión no es válida o expiró: vuelve a entrar.'
    case 403:
      return 'No tienes permiso: para comprar hace falta el rol "buyer". Lo comprueba el gateway, no esta página.'
    case 429:
      return 'Demasiadas compras seguidas: el gateway deja 5 de golpe y luego 1 por segundo. Espera un momento.'
    case 502:
    case 503:
    case 504:
      return 'El servicio no responde ahora mismo. Vuelve a intentarlo en unos segundos.'
    default:
      return typeof detail === 'string' ? detail : `Error HTTP ${status}`
  }
}
