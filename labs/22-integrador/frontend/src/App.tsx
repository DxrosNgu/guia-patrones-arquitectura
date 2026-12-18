import { useCallback, useEffect, useState } from 'react'
import type { User, UserManager } from 'oidc-client-ts'
import { ApiError, call } from './api'
import type { AppConfig } from './config'
import {
  addToCart, cartTotal, entryKind, historyStatusInfo, isCancellable, isFinal, money, rolesOf,
  sagaStateInfo, setQuantity, toOrderRequest, traceUrl,
  type CartLine, type EntryKind, type HistoryOrder, type OrderView, type Product,
} from './shop'

const ICON: Record<EntryKind, string> = { step: '●', compensation: '↩', failure: '✕', ignored: '○', timeout: '⏱' }
const CART_KEY = 'mercado.cart'

interface Notice {
  text: string
  traceId?: string | null
}

interface Purchase {
  orderId: string
  traceId: string | null
  remaining: number | null
}

/** Llama a `fn` cada `ms` mientras `enabled`; espera a que termine una vuelta antes de la siguiente. */
function usePolling(fn: () => Promise<void>, ms: number, enabled = true) {
  useEffect(() => {
    if (!enabled) return
    let alive = true
    let timer: ReturnType<typeof setTimeout>
    const tick = () => {
      fn().catch(() => {}).finally(() => { if (alive) timer = setTimeout(tick, ms) })
    }
    tick()
    return () => { alive = false; clearTimeout(timer) }
  }, [fn, ms, enabled])
}

/** El carrito vive en sessionStorage: así sobrevive al viaje de ida y vuelta a Keycloak. */
function useCart() {
  const [cart, setCart] = useState<CartLine[]>(() => {
    try {
      return JSON.parse(sessionStorage.getItem(CART_KEY) ?? '[]')
    } catch {
      return []
    }
  })
  useEffect(() => {
    try {
      sessionStorage.setItem(CART_KEY, JSON.stringify(cart))
    } catch {
      // sin almacenamiento (modo privado estricto): el carrito vive solo en memoria
    }
  }, [cart])
  return [cart, setCart] as const
}

function Chip({ label, tone }: { label: string; tone: string }) {
  return <span className={`chip tone-${tone}`}>{label}</span>
}

function TraceLink({ grafanaUrl, traceId }: { grafanaUrl: string; traceId?: string | null }) {
  if (!traceId) return null
  return (
    <a className="trace" href={traceUrl(grafanaUrl, traceId)} target="_blank" rel="noreferrer">
      ver la traza <code>{traceId.slice(0, 8)}</code> en Grafana ↗
    </a>
  )
}

function SagaDetail({ order, onCancel, grafanaUrl, traceId }: {
  order: OrderView | null
  onCancel: (id: string) => void
  grafanaUrl: string
  traceId: string | null
}) {
  if (!order) return <p className="muted">Elige un pedido de «Mis pedidos» para ver su saga paso a paso.</p>
  const state = sagaStateInfo(order.sagaState)
  return (
    <div>
      <div className="row">
        <code className="id">{order.id.slice(0, 8)}</code>
        <Chip {...state} />
        <span className="num">{money(order.total, order.currency)}</span>
        {isCancellable(order.sagaState) && (
          <button className="danger small" onClick={() => onCancel(order.id)}>Cancelar</button>
        )}
      </div>
      <ul className="items">
        {order.items.map((i) => <li key={i.sku}>{i.quantity} × {i.name} <span className="muted">({money(i.unitPrice)})</span></li>)}
      </ul>
      {order.pendingCompensations && <p className="muted">Compensación pendiente: {order.pendingCompensations}</p>}
      <ol className="timeline">
        {(order.timeline ?? []).map((entry) => {
          const kind = entryKind(entry)
          return (
            <li key={entry.id} className={`entry ${kind}`}>
              <span className="icon" aria-hidden>{ICON[kind]}</span>
              <div>
                <div className="entry-type">{entry.eventType}</div>
                <div className="entry-text">{entry.description}</div>
              </div>
              <time>{new Date(entry.at).toLocaleTimeString()}</time>
            </li>
          )
        })}
      </ol>
      {!isFinal(order.sagaState) && <p className="muted waiting">⏳ El orquestador espera la respuesta del paso actual…</p>}
      <TraceLink grafanaUrl={grafanaUrl} traceId={traceId} />
    </div>
  )
}

export default function App({ config, userManager }: { config: AppConfig; userManager: UserManager }) {
  const [user, setUser] = useState<User | null>(null)
  const [catalog, setCatalog] = useState<Product[]>([])
  const [cart, setCart] = useCart()
  const [history, setHistory] = useState<HistoryOrder[]>([])
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [selected, setSelected] = useState<OrderView | null>(null)
  const [purchase, setPurchase] = useState<Purchase | null>(null)
  const [notice, setNotice] = useState<Notice | null>(null)
  const [busy, setBusy] = useState(false)

  const token = user && !user.expired ? user.access_token : undefined
  const roles = rolesOf(token)
  const isBuyer = roles.includes('buyer')

  // Sesión: la que ya estaba en sessionStorage, más los cambios (login, renovación, logout).
  useEffect(() => {
    userManager.getUser().then(setUser)
    const loaded = (u: User) => setUser(u)
    const unloaded = () => setUser(null)
    userManager.events.addUserLoaded(loaded)
    userManager.events.addUserUnloaded(unloaded)
    userManager.events.addAccessTokenExpired(unloaded)
    return () => {
      userManager.events.removeUserLoaded(loaded)
      userManager.events.removeUserUnloaded(unloaded)
      userManager.events.removeAccessTokenExpired(unloaded)
    }
  }, [userManager])

  // El catálogo es PÚBLICO: se ve sin entrar (el gateway lo deja pasar sin token).
  useEffect(() => {
    call<Product[]>('/api/catalog').then((r) => setCatalog(r.data))
      .catch((e: ApiError) => setNotice({ text: `No se pudo cargar el catálogo: ${e.message}`, traceId: e.traceId }))
  }, [])

  // «Mis pedidos» sale del LADO DE LECTURA (history-api sobre MongoDB), no de orders.
  const refreshHistory = useCallback(async () => {
    if (!token) return
    setHistory((await call<HistoryOrder[]>('/api/history', { token })).data)
  }, [token])
  usePolling(refreshHistory, 2000, Boolean(token))

  // El detalle (con la saga paso a paso) sale del LADO DE ESCRITURA: orders.
  const refreshSelected = useCallback(async () => {
    if (!token || !selectedId) return
    setSelected((await call<OrderView>(`/api/orders/${selectedId}`, { token })).data)
  }, [token, selectedId])
  usePolling(refreshSelected, 1000, Boolean(token && selectedId) && !(selected && isFinal(selected.sagaState)))

  async function buy() {
    if (!user) return userManager.signinRedirect()
    setBusy(true)
    setNotice(null)
    try {
      const result = await call<OrderView>('/api/orders', { method: 'POST', body: toOrderRequest(cart), token })
      const id = result.data.id
      setCart([])
      setPurchase({ orderId: id, traceId: result.traceId, remaining: result.rateLimitRemaining })
      setSelected(null)
      setSelectedId(id)
      // Read-your-writes (lab 14): la vista de lectura se actualiza con retraso. En vez de listar
      // y no ver el pedido recién hecho, esperamos (máx. 5 s) a que la proyección tenga su versión 1.
      await call(`/api/history/${id}?minVersion=1&waitMs=5000`, { token }).catch(() => {})
      await refreshHistory()
    } catch (e) {
      const error = e as ApiError
      setNotice({ text: error.message, traceId: error.traceId })
    } finally {
      setBusy(false)
    }
  }

  async function cancel(id: string) {
    setNotice(null)
    try {
      setSelected((await call<OrderView>(`/api/orders/${id}/cancel`, { method: 'POST', token })).data)
    } catch (e) {
      const error = e as ApiError
      setNotice({ text: error.message, traceId: error.traceId })
    }
  }

  function select(id: string) {
    setSelected(null)
    setSelectedId(id)
  }

  async function logout() {
    setHistory([])
    setSelectedId(null)
    setSelected(null)
    setPurchase(null)
    await userManager.signoutRedirect()
  }

  return (
    <>
      <header>
        <div className="brand">
          <h1>Mercado de Inventos</h1>
          <span className="muted-light">lab 22 · todos los patrones juntos</span>
        </div>
        <div className="session">
          {user ? (
            <>
              <span className="who">{user.profile.preferred_username}</span>
              <Chip label={isBuyer ? 'comprador' : 'sin rol buyer'} tone={isBuyer ? 'ok' : 'warn'} />
              <button className="light" onClick={logout}>Salir</button>
            </>
          ) : (
            <button className="light" onClick={() => userManager.signinRedirect()}>Entrar</button>
          )}
        </div>
      </header>
      <main>
        {notice && (
          <p className="alert" role="alert">
            {notice.text} <TraceLink grafanaUrl={config.grafanaUrl} traceId={notice.traceId} />
          </p>
        )}
        {user && !isBuyer && (
          <p className="info">
            Tu usuario no tiene el rol <b>buyer</b>: puedes mirar el catálogo y tu historial, pero el gateway
            rechazará la compra con 403. Pruébalo: esta página no lo impide, lo impide el servidor.
          </p>
        )}
        <section className="grid">
          <div className="panel">
            <h2>Catálogo</h2>
            <ul className="products">
              {catalog.map((p) => (
                <li key={p.sku}>
                  <div>
                    <div className="product-name">{p.name}</div>
                    <div className="muted small-text">{p.sku} · {money(p.price)}</div>
                  </div>
                  <button className="small" onClick={() => setCart((c) => addToCart(c, p))}>Agregar</button>
                </li>
              ))}
            </ul>
          </div>

          <div className="panel">
            <h2>Carrito</h2>
            {cart.length === 0 && <p className="muted">Vacío. Agrega algo del catálogo.</p>}
            {cart.length > 0 && (
              <>
                <table>
                  <tbody>
                    {cart.map((l) => (
                      <tr key={l.sku}>
                        <td>{l.name}</td>
                        <td className="qty">
                          <button className="small" aria-label={`Quitar uno de ${l.name}`}
                            onClick={() => setCart((c) => setQuantity(c, l.sku, l.quantity - 1))}>−</button>
                          <span>{l.quantity}</span>
                          <button className="small" aria-label={`Agregar uno de ${l.name}`}
                            onClick={() => setCart((c) => setQuantity(c, l.sku, l.quantity + 1))}>+</button>
                        </td>
                        <td className="num">{money(l.price * l.quantity)}</td>
                      </tr>
                    ))}
                    <tr className="total"><td>Total</td><td /><td className="num">{money(cartTotal(cart))}</td></tr>
                  </tbody>
                </table>
                <button className="primary wide" disabled={busy} onClick={buy}>
                  {user ? (busy ? 'Enviando…' : 'Comprar') : 'Entra para comprar'}
                </button>
                <p className="muted small-text">El precio final lo pone el servidor, no esta página.</p>
              </>
            )}
            {purchase && (
              <div className="purchase">
                Pedido <code>{purchase.orderId.slice(0, 8)}</code> aceptado (202). La saga sigue en segundo plano.
                {purchase.remaining !== null && <div className="muted small-text">Te quedan {purchase.remaining} compras antes del límite del gateway.</div>}
                <TraceLink grafanaUrl={config.grafanaUrl} traceId={purchase.traceId} />
              </div>
            )}

            <h2 className="spaced">Mis pedidos <small>lado de lectura · MongoDB</small></h2>
            {!user && <p className="muted">Entra para ver tus pedidos.</p>}
            {user && history.length === 0 && <p className="muted">Todavía no tienes pedidos.</p>}
            <ul className="orders">
              {history.map((o) => (
                <li key={o.id} className={o.id === selectedId ? 'selected' : ''} onClick={() => select(o.id)}>
                  <code className="id">{o.id.slice(0, 8)}</code>
                  <span className="summary">{o.summary}</span>
                  <Chip {...historyStatusInfo(o.status)} />
                </li>
              ))}
            </ul>
          </div>

          <div className="panel">
            <h2>La saga, paso a paso <small>lado de escritura · orders</small></h2>
            <SagaDetail order={selected} onCancel={cancel} grafanaUrl={config.grafanaUrl}
              traceId={purchase?.orderId === selected?.id ? purchase?.traceId ?? null : null} />
          </div>
        </section>
      </main>
    </>
  )
}
