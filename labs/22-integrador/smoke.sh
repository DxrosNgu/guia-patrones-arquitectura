#!/usr/bin/env bash
# Prueba de humo del lab 22: el recorrido completo, SIEMPRE por la puerta de entrada (el frontend en
# :3000 → gateway), como lo haría el navegador. Pensada para un lab recién levantado:
#   docker compose down -v && docker compose up --build -d && ./smoke.sh
#
# Los tokens se piden con "direct grant" (usuario y contraseña por API) solo porque esto es un script;
# la página usa Authorization Code + PKCE (ver frontend/src/auth.ts).
set -euo pipefail
cd "$(dirname "$0")"

WEB=http://localhost:3000
KEYCLOAK=http://localhost:8180/realms/mercado
PROVIDER=http://localhost:8122
fail() { echo "❌ $1"; exit 1; }
ok()   { echo "✅ $1"; }

wait_url() { for _ in $(seq 1 120); do curl -fsS -o /dev/null "$1" 2>/dev/null && return 0; sleep 2; done; fail "$1 no responde"; }
token() {
  curl -fsS "$KEYCLOAK/protocol/openid-connect/token" -d grant_type=password -d client_id=web \
    -d username="$1" -d password="$1" | grep -o '"access_token":"[^"]*"' | cut -d'"' -f4
}
field() { grep -o "\"$1\":\"[^\"]*\"" | head -1 | cut -d'"' -f4; }
status_of() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
buy() { # token items-json → cuerpo de la respuesta (falla si no es 202)
  curl -fsS -X POST "$WEB/api/orders" -H "Authorization: Bearer $1" -H 'Content-Type: application/json' \
    -d "{\"items\":$2}"
}
order() { curl -fsS "$WEB/api/orders/$2" -H "Authorization: Bearer $1"; }
saga_state() { order "$1" "$2" | field sagaState; }
wait_state() { # token id estado [segundos]
  for _ in $(seq 1 "${4:-40}"); do [ "$(saga_state "$1" "$2")" = "$3" ] && return 0; sleep 1; done
  fail "la saga $2 debía llegar a $3 y está en $(saga_state "$1" "$2")"
}
provider_chaos() { curl -fsS -X PUT "$PROVIDER/admin/chaos" -H 'Content-Type: application/json' -d "$1" >/dev/null; }
provider_requests() { curl -fsS "$PROVIDER/admin/stats" | grep -o '"requests":[0-9]*' | cut -d: -f2; }

wait_url "$WEB/config.json"
wait_url "$KEYCLOAK/.well-known/openid-configuration"
wait_url "$WEB/api/catalog"
provider_chaos '{}'

# ── 1. Identidad en el borde ─────────────────────────────────────────────
[ "$(curl -fsS "$WEB/api/catalog" | grep -o '"sku"' | wc -l | tr -d ' ')" = 6 ] || fail "el catálogo debía tener 6 productos"
ok "El catálogo es público: 6 productos sin token"

ANA=$(token ana); CARLA=$(token carla); BETO=$(token beto)
[ "$(status_of -X POST "$WEB/api/orders" -H 'Content-Type: application/json' -d '{"items":[]}')" = 401 ] || fail "sin token debía ser 401"
[ "$(status_of -X POST "$WEB/api/orders" -H "Authorization: Bearer $BETO" -H 'Content-Type: application/json' \
  -d '{"items":[{"sku":"INV-001","quantity":1}]}')" = 403 ] || fail "beto (sin rol buyer) debía recibir 403"
ok "Comprar exige token (401) y el rol buyer (403 para beto): lo decide el gateway"

# ── 2. La compra: saga + precio del servidor + traza ─────────────────────
HEADERS=$(mktemp); trap 'rm -f "$HEADERS"' EXIT
BODY=$(curl -fsS -D "$HEADERS" -X POST "$WEB/api/orders" -H "Authorization: Bearer $ANA" -H 'Content-Type: application/json' \
  -d '{"items":[{"sku":"INV-001","quantity":2},{"sku":"INV-004","quantity":1}]}')
ID=$(echo "$BODY" | field id)
TRACE=$(grep -i '^x-trace-id:' "$HEADERS" | cut -d' ' -f2 | tr -d '\r')
echo "$BODY" | grep -q '"total":125.3' || fail "el total debía calcularlo orders con SUS precios (125.30): $BODY"
[ -n "$TRACE" ] || fail "la respuesta debía traer X-Trace-Id"
ok "Compra aceptada (202): total 125,30 calculado por orders, cliente sacado del token, traza $TRACE"

# Read-your-writes: la vista de lectura aún puede no tenerlo; se le pide que espere a la versión 1.
curl -fsS "$WEB/api/history/$ID?minVersion=1&waitMs=8000" -H "Authorization: Bearer $ANA" | grep -q '"summary":"2 × Paraguas solar' \
  || fail "el historial debía tener el pedido (read-your-writes)"
wait_state "$ANA" "$ID" APPROVED
curl -fsS "$WEB/api/history/$ID?minVersion=2&waitMs=8000" -H "Authorization: Bearer $ANA" | grep -q '"status":"APPROVED"' \
  || fail "la proyección debía llegar a APPROVED (versión 2)"
ok "Saga APPROVED y el historial (CQRS) la refleja: OrderPlaced v1 → OrderStatusChanged v2"

# ── 3. Cada quien ve lo suyo ─────────────────────────────────────────────
[ "$(status_of "$WEB/api/orders/$ID" -H "Authorization: Bearer $CARLA")" = 404 ] || fail "carla no debía ver el pedido de ana (orders)"
[ "$(status_of "$WEB/api/history/$ID" -H "Authorization: Bearer $CARLA")" = 404 ] || fail "carla no debía ver el pedido de ana (historial)"
curl -fsS "$WEB/api/history" -H "Authorization: Bearer $CARLA" -H 'X-User: ana' | grep -q "$ID" \
  && fail "un X-User falsificado no debía dar acceso al historial de ana"
ok "Un pedido ajeno es 404 en orders y en el historial; un X-User falsificado no sirve (el gateway lo pisa)"

# ── 4. Los caminos que fallan ────────────────────────────────────────────
ID=$(buy "$ANA" '[{"sku":"INV-002","quantity":1}]' | field id); wait_state "$ANA" "$ID" REJECTED
ok "Sin stock (INV-002) → REJECTED sin cobrar"

ID=$(buy "$ANA" '[{"sku":"INV-003","quantity":9}]' | field id); wait_state "$ANA" "$ID" REJECTED
order "$ANA" "$ID" | grep -q '"eventType":"StockReleased"' || fail "el rechazo del pago debía liberar el stock"
ok "9 mochilas = 1080 > 1000: la pasarela rechaza → StockReleased → REJECTED"

# ── 5. La pasarela se cae: reintentos y circuit breaker ──────────────────
provider_chaos '{"down":true}'
before=$(provider_requests)
ID=$(buy "$ANA" '[{"sku":"INV-006","quantity":1}]' | field id); wait_state "$ANA" "$ID" REJECTED
first=$(( $(provider_requests) - before ))
[ "$first" -ge 2 ] || fail "payments debía reintentar contra la pasarela caída ($first llamada)"
order "$ANA" "$ID" | grep -q 'La pasarela no está disponible' || fail "el motivo debía ser la pasarela caída"
# El circuito mira las ÚLTIMAS 4 llamadas, incluidas las buenas de antes: con 2 éxitos previos, 2 fallos
# ya son el 50 % y se abre a mitad de los reintentos (por eso 2 o 3 llamadas). Desde ahí payments deja de
# insistir: 0 llamadas, o 1 si le toca la llamada de prueba del estado semiabierto (a los 10 s).
open_calls=""
for _ in 1 2 3; do
  before=$(provider_requests)
  ID=$(buy "$ANA" '[{"sku":"INV-006","quantity":1}]' | field id); wait_state "$ANA" "$ID" REJECTED
  if order "$ANA" "$ID" | grep -q 'CircuitBreakerOpenException'; then open_calls=$(( $(provider_requests) - before )); break; fi
done
[ -n "$open_calls" ] || fail "con la pasarela caída, el circuito debía abrirse"
[ "$open_calls" -le 1 ] || fail "con el circuito abierto, payments no debía reintentar contra la pasarela ($open_calls llamadas)"
provider_chaos '{}'
ok "Pasarela caída: payments reintenta ($first llamadas) y el circuito se abre; el cobro siguiente hace $open_calls"
sleep 11   # el circuito pasa a semiabierto a los 10 s
ID=$(buy "$ANA" '[{"sku":"INV-006","quantity":1}]' | field id); wait_state "$ANA" "$ID" APPROVED
ok "La pasarela vuelve y, pasado el delay, el circuito se cierra: APPROVED"

# ── 6. Rate limit solo para comprar ──────────────────────────────────────
codes=""; for _ in $(seq 1 8); do
  codes="$codes $(status_of -X POST "$WEB/api/orders" -H "Authorization: Bearer $CARLA" -H 'Content-Type: application/json' \
    -d '{"items":[{"sku":"INV-004","quantity":1}]}')"
done
echo "$codes" | grep -q 429 || fail "8 compras seguidas debían chocar con el límite (429): $codes"
[ "$(status_of "$WEB/api/history" -H "Authorization: Bearer $CARLA")" = 200 ] || fail "el límite no debía afectar a las lecturas"
ok "8 compras seguidas de carla:$codes → el gateway corta con 429; leer sigue libre"

# ── 7. Una traza cruza los 6 servicios ───────────────────────────────────
expected="gateway inventory order-history-projector orders payments shipping"
for _ in $(seq 1 30); do
  services=$(docker compose exec -T lgtm curl -fsS "http://localhost:3200/api/traces/$TRACE" 2>/dev/null \
    | grep -o '"key":"service.name","value":{"stringValue":"[^"]*"' | cut -d'"' -f10 | LC_ALL=C sort -u | tr '\n' ' ' | sed 's/ $//' || true)
  [ "$services" = "$expected" ] && break; sleep 2
done
[ "$services" = "$expected" ] || fail "la traza $TRACE debía cruzar: $expected (tiene: $services)"
ok "La traza de la compra cruza los 6 servicios: $services"

echo "🎉 Lab 22 OK"
