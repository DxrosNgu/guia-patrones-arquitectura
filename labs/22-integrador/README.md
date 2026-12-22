# 22 · Proyecto integrador

> Mercado de Inventos completo: una tienda React con login real, un gateway, una saga orquestada sobre Kafka, outbox, CQRS, observabilidad de punta a punta y resiliencia ante una pasarela externa. Todo se levanta en **local, dev y prod**. El objetivo no es sumar patrones: es **decidir** dónde va cada uno y, sobre todo, dónde **no** va ninguno.

**Patrones:** los de los labs 07, 10, 11, 12, 14, 15 y 17, juntos · Authorization Code + PKCE · Identity propagation · Externalized configuration en runtime
**Stack:** React + TypeScript (oidc-client-ts) · Spring Cloud Gateway · Quarkus (orders, payments) · FastAPI (inventory, shipping, order-history) · **Infra:** PostgreSQL, Kafka, MongoDB, Redis, Keycloak, Grafana LGTM · **Tiempo estimado:** 3 h · **Requiere:** idealmente todos; como mínimo 07, 10, 14, 15 y 17 · **RAM:** ~8 GB libres para Docker

![La tienda: catálogo, carrito, "Mis pedidos" desde la vista de lectura y la saga paso a paso desde orders](docs/ui.png)

*ana compró 2 paraguas y una taza. La compra se aceptó (202) y la saga siguió en segundo plano: reservó stock, cobró, programó el envío y terminó `APPROVED`. "Mis pedidos" sale de MongoDB (lado de lectura) y el detalle sale de orders (lado de escritura). Cada compra enlaza su traza en Grafana.*

---

## El sistema

```mermaid
flowchart LR
    B["Navegador<br/>React"] -->|login PKCE| KC["Keycloak"]
    B -->|/api + JWT| N["nginx<br/>(frontend)"]
    N --> G["gateway<br/>JWT · rol · rate limit · X-User"]
    G -->|/api/catalog · /api/orders| O["orders<br/>catálogo + orquestador"]
    G -->|/api/history| HA["history-api<br/>lado de lectura"]
    G -.-> R[("Redis")]
    O -->|comandos: outbox → Kafka| I["inventory"]
    O -->|comandos| P["payments"]
    O -->|comandos| S["shipping"]
    I -->|respuestas: outbox → Kafka| O
    P -->|respuestas| O
    S -->|respuestas| O
    P -->|HTTP: timeout · retry · circuit breaker| PP["pasarela externa<br/>(simulada)"]
    O -->|orders.events| HP["history-projector"]
    HP --> M[("MongoDB")]
    HA --> M
```

Cada servicio tiene su propia base (Database per Service, lab 05) y todos mandan trazas, métricas y logs a Grafana LGTM.

## Qué patrón vive dónde

| Pieza | Patrón | Por qué AQUÍ | Viene del lab |
|---|---|---|---|
| Frontend | Authorization Code + **PKCE** ([`auth.ts`](frontend/src/auth.ts)) | Es una SPA: no puede guardar un secreto ni debe ver la contraseña | 07 (allí con `token.sh`) |
| Frontend | Config en runtime ([`/config.json`](frontend/nginx/default.conf.template)) | La misma imagen sirve en los 3 ambientes; cambia dónde está Keycloak | 01 |
| gateway | **API Gateway** · JWT · rol `buyer` ([`SecurityConfig`](gateway/src/main/java/com/mercadoinventos/gateway/SecurityConfig.java)) | Un solo lugar valida tokens; el navegador no conoce los servicios | 07 |
| gateway | **Rate limiting** solo en `POST /api/orders` | Comprar crea una saga (cara); leer es barato | 07 |
| gateway | **Identity propagation**: `X-User` ([`IdentityHeaderFilter`](gateway/src/main/java/com/mercadoinventos/gateway/IdentityHeaderFilter.java)) | history-api es Python y no valida JWT: confía en el gateway, que **pisa** el header que mande el cliente | nuevo |
| orders | Precio desde **su** catálogo ([`OrderResource`](services/orders/src/main/java/com/mercadoinventos/orders/OrderResource.java)) | El navegador manda sku y cantidad; precio y cliente nunca viajan en el cuerpo | 03 |
| orders | **Saga orquestada** ([`OrderSagaOrchestrator`](services/orders/src/main/java/com/mercadoinventos/orders/OrderSagaOrchestrator.java)) | 4 servicios, compensaciones y timeouts: el flujo tiene que estar escrito en un lugar | 17 |
| todos los que escriben | **Transactional Outbox** + Polling Publisher | Guardar y publicar en la misma transacción | 15 |
| participantes | **Idempotent Consumer** (inbox) | Kafka entrega *al menos una vez* | 12 |
| payments | **Timeout · Retry · Circuit Breaker** ([`PaymentGateway`](services/payments/src/main/java/com/mercadoinventos/payments/PaymentGateway.java)) + **Idempotency Key** | La pasarela es de otro: lenta, caída o con errores; un reintento no puede cobrar dos veces | 11 y 12 |
| order-history | **CQRS** ([`projection.py`](services/order-history/app/projection.py)) + read-your-writes | "Mis pedidos" con nombres y resumen, sin consultar 4 servicios | 14 |
| todo | **Distributed tracing** con el `traceparent` viajando **por el outbox** | Una compra atraviesa 6 servicios y Kafka; sin la traza no se ve dónde se fue el tiempo | 10 |

## Dónde NO (y por qué)

Este es el ejercicio de verdad: cada patrón de la tabla siguiente estaba disponible y **no** se usó.

| Patrón | Dónde podría ir | Por qué no |
|---|---|---|
| **BFF** (09) | Entre la web y los servicios | Una sola web con pantallas simples: el gateway ya enruta y "Mis pedidos" ya está precalculado por CQRS. Un BFF sería otro servicio sin trabajo propio. Sí haría falta para sacar los tokens del navegador (ver *Lo que apareció*). |
| **Cache-Aside** (13) | Catálogo | 6 productos que Postgres sirve en milisegundos. La caché sumaría invalidación y un dato que puede estar viejo, a cambio de nada medible. Se agrega cuando una métrica lo pida. |
| **Saga por coreografía** (16) | La compra | Con 4 pasos, compensaciones, cancelación y timeouts, la coreografía reparte el flujo en 4 repos. La orquestación lo deja en un archivo. |
| **Event Sourcing** (18) | Pedidos | La historia que se necesita (la línea de tiempo de la saga) ya se guarda como registro. Derivar el estado de eventos no responde ninguna pregunta del negocio. |
| **CDC / Log Tailing** (15) | Outbox | El *polling* cada 500 ms basta y no suma Debezium. Su costo se ve en la latencia (ver *Lo que apareció*). |
| **Circuit breaker entre nuestros servicios** (11) | orders → inventory… | Hablan por Kafka: si inventory se cae, los comandos esperan en el topic. No hay llamada que cortar. El circuit breaker está donde hay una llamada **síncrona** a algo ajeno. |
| **Service Discovery** (08) | Todos | El DNS de Compose (y en Kubernetes, los *Services*) ya resuelve nombres. |
| **Anti-Corruption Layer** (19) | Pasarela de pagos | Habla JSON simple y su modelo es casi el nuestro. Si fuera el transportista legado con XML, sí. |
| **Micro-frontends** (21) | La web | Un equipo, una web. |
| **Strangler Fig** (20) | — | No hay sistema legado que migrar. |

> **La pregunta incómoda:** con un solo equipo, esta tienda funcionaría mejor como **monolito modular** (lab 04) con un outbox para los eventos. Los microservicios se justifican cuando varios equipos necesitan desplegar por separado. El lab existe para ver los patrones juntos, no para recomendar esta arquitectura por defecto.

## Levántalo

```bash
docker compose up --build -d
```

```bash
./smoke.sh
```

Abre http://localhost:3000. El catálogo se ve sin entrar; para comprar, **Entrar** te lleva a Keycloak:

| Usuario / contraseña | Rol | Qué puede hacer |
|---|---|---|
| `ana` / `ana` | buyer | Comprar y ver sus pedidos |
| `carla` / `carla` | buyer | Lo mismo; sirve para ver que no ve los pedidos de ana |
| `beto` / `beto` | — | Mirar y ver su historial; el gateway le responde 403 al comprar |

Además: Grafana en http://localhost:3001, Keycloak en http://localhost:8180 (admin/admin) y Kafka UI en http://localhost:8090. [`requests.http`](requests.http) tiene cada llamada lista para lanzar.

**Modo desarrollo del frontend:** con el stack arriba, `cd frontend && npm install && npm run dev` abre http://localhost:5173 con recarga en caliente. Vite hace de proxy de `/api` al gateway, igual que nginx.

## Una compra, de punta a punta

1. **Login.** La web redirige a Keycloak con un `code_challenge` (PKCE, S256). La contraseña se escribe en Keycloak. A la vuelta, `oidc-client-ts` canjea el código y el `code_verifier` por los tokens, y los guarda en `sessionStorage`. El carrito sobrevive al viaje porque también está en `sessionStorage`.
2. **Comprar.** `POST /api/orders` con `{"items":[{"sku","quantity"}]}` y el access token. nginx lo pasa al gateway, que valida la firma, exige el rol `buyer`, descuenta del límite de compras y reemplaza `X-User` por el usuario del token.
3. **orders** pone los precios desde su catálogo y guarda en **una** transacción el pedido, el estado de la saga, el comando `ReserveStock` y el evento `OrderPlaced` en el outbox, con el `traceparent` de la petición. Responde **202**: la compra sigue en segundo plano.
4. **La saga.** El relay publica el comando con el `traceparent` como header de Kafka. inventory reserva y responde por **su** outbox. orders manda `ChargePayment`; payments llama a la pasarela con timeout, reintentos y circuit breaker. Después, `ScheduleShipment`. Si algo falla, el orquestador ordena las compensaciones (`ReleaseStock`, `RefundPayment`).
5. **La vista de lectura.** `OrderPlaced` (versión 1) y, al terminar la saga, `OrderStatusChanged` (versión 2) llegan por `orders.events` al proyector, que actualiza MongoDB. Para que el pedido recién creado aparezca en "Mis pedidos", la web pide `GET /api/history/{id}?minVersion=1&waitMs=5000`: *read-your-writes*.
6. **La traza.** La respuesta del POST trae `X-Trace-Id`. La web lo enlaza a Grafana, y ahí se ve la compra entera:

![La traza de una compra en Grafana: 52 spans en 6 servicios](docs/traza.png)

## Tres ambientes

La **misma imagen** corre en los tres. Cambia la configuración:

| | local | dev | prod |
|---|---|---|---|
| Comando | `docker compose up --build -d` | `docker compose -f compose.yaml -f compose.dev.yaml --env-file .env.dev --env-file .env.dev.secrets up -d` | `docker compose -f compose.yaml -f compose.prod.yaml --env-file .env.prod up -d` |
| Web · Keycloak · Grafana | 3000 · 8180 · 3001 | 3100 · 8280 · 3101 | 3200 · 8380 · 3201 |
| Imágenes | se compilan | las de local (`build: !reset null`) | las de local |
| Contraseñas de BD | el nombre de la base | variables (`.env.dev.secrets`) | **archivos** en `/run/secrets` |
| Otros puertos | todos, para mirar adentro | ninguno | ninguno |
| Trazas guardadas | todas | todas | **1 de cada 10** |
| Grafana | anónimo como admin | anónimo como admin | con contraseña, sin anónimo |
| Kafka UI | sí | sí | no |
| Reinicio y límites | — | — | `restart: unless-stopped` y memoria por servicio |

Los tres no caben a la vez en una laptop: baja uno (`docker compose -p lab22-integrador-dev down`) antes de subir otro. Los secretos de dev y prod salen de [`.env.dev.secrets.example`](.env.dev.secrets.example) y de [`secrets/`](secrets/README.md) (copia los `*.example` y pon valores propios).

**Lo que cambia por ambiente, y cómo llega a cada pieza:**

- **La URL pública de Keycloak.** Los tokens llevan `iss = http://localhost:<puerto>/realms/mercado`. orders, payments y el gateway validan contra ese emisor (`KEYCLOAK_PORT` en `compose.yaml`), y la web lo lee de `/config.json`, que nginx genera al arrancar con [`default.conf.template`](frontend/nginx/default.conf.template). Cada ambiente registra su propia URL de redirección en Keycloak. En el lab, el realm compartido trae las tres.
- **Las contraseñas.** El init de Postgres ([`01-databases.sh`](../../infra/postgres/init/01-databases.sh)) crea cada usuario con la contraseña de `/run/secrets/<base>_db_password`, o de `<BASE>_DB_PASSWORD`, o con el nombre de la base. Los servicios la leen con la convención `*_FILE` ([`docker-entrypoint.sh`](shared/docker/docker-entrypoint.sh)). En los servicios Python, la contraseña llega **aparte** (`DATABASE_PASSWORD`) y la URL deja de ser un secreto. Keycloak no entiende `*_FILE`: en prod se envuelve su arranque. Grafana usa `$__file{...}`.
- **El muestreo.** El gateway es la raíz de cada traza y decide si se guarda (`parentbased_traceidratio`). Esa decisión viaja en el `traceparent`, también por el outbox y Kafka, y los demás servicios la respetan. Al probarlo en prod, quedaron guardadas 13 trazas de 100 peticiones. El `traceId` igual va en cada log y en `X-Trace-Id`: lo que falta en las demás es el detalle de los spans.

## Lo que apareció al juntarlo todo

Cosas que ningún lab por separado mostró:

1. **El gateway seguía llamando a la IP vieja.** Al recrear `orders`, el contenedor nuevo recibió otra IP y el gateway respondió 500 (`Connection refused`) durante minutos. Reactor Netty no usa el resolver de la JVM: respeta el TTL del DNS de Docker, que es de 600 s. [`UpstreamDnsConfig`](gateway/src/main/java/com/mercadoinventos/gateway/UpstreamDnsConfig.java) lo baja a 10 s. Es el mismo problema que el `resolver` de nginx (lab 16).
2. **Tempo se llenó de trazas huérfanas.** El relay del outbox y el vigilante de timeouts consultan la base cada 500 ms, y cada consulta sin petición detrás abría una traza nueva: un par por segundo de puro ruido. [`NoRootDbSpans`](services/orders/src/main/java/com/mercadoinventos/orders/NoRootDbSpans.java) es un *sampler* con una regla: una consulta a la base nunca **inicia** una traza.
3. **La compra tarda 5-7 s.** La traza lo explica: son 6 saltos por Kafka y cada uno espera a un relay de outbox y a un consumidor. No se optimizó porque la web no espera (202 + read-your-writes). Si hiciera falta, las opciones son CDC (lab 15) o sondear más seguido (más carga en la base).
4. **Los tokens viven en el navegador.** Cualquier script que corra en la página puede leer `sessionStorage`. React escapa lo que pinta, y nginx manda una **Content-Security-Policy** que solo permite scripts de la propia página y conexiones a ella y a Keycloak. Lo más seguro es un **BFF** con cookie `httpOnly`: el servidor guarda los tokens y el navegador nunca los ve. Es el siguiente paso si la tienda manejara datos sensibles.
5. ⚠️ **history-api confía en `X-User`.** Es seguro solo si nadie más que el gateway puede llegarle. En local, el puerto 8108 está publicado para mirar adentro (solo en `127.0.0.1`), y desde tu máquina cualquiera puede mandar `X-User: ana`. En dev y prod no se publica. La defensa en profundidad es que history-api también valide el JWT (con el JWKS de Keycloak, como hacen orders y payments).
6. **El cliente puede pedir que su traza se guarde.** El gateway respeta un `traceparent` entrante con el flag de muestreo. En prod podrías ignorarlo en el borde; aquí se dejó porque ayuda a depurar.
7. **`GF_SECURITY_ADMIN_PASSWORD__FILE`**, que documenta Grafana, no tuvo efecto en Grafana 13.3 (lo probé aislado). `$__file{...}` sí. Moraleja: un secreto no está configurado hasta que pruebas que la contraseña vieja **no** entra.

## Rómpelo

1. **Sin rol.** Entra como `beto` y compra: el gateway responde 403 y la página lo explica. La página no lo impide; lo impide el servidor.

   ![beto intenta comprar](docs/sin-rol.png)
2. **Pago rechazado.** Compra 9 mochilas (1080 > 1000). La pasarela rechaza, el orquestador ordena `ReleaseStock` y el pedido queda `REJECTED`.

   ![La compensación en la línea de tiempo](docs/pago-rechazado.png)
3. **Pasarela caída.** `PUT http://localhost:8122/admin/chaos` con `{"down": true}` y compra varias veces, mirando `GET http://localhost:8122/admin/stats` entre una y otra. La primera falla tras reintentar. Las siguientes fallan al instante: el circuito está abierto y payments ni llama. Vuelve a `{}`, espera 10 s y compra: el circuito se cierra.

   ¿Por qué la primera hace a veces 2 llamadas y no 3 (1 + 2 reintentos)? El circuito mira las **últimas 4 llamadas**, incluidas las buenas de antes. Con 2 éxitos previos, 2 fallos ya son el 50 % y se abre a mitad de los reintentos.
4. **Clics impacientes.** Compra 8 veces seguidas: desde la sexta o séptima, 429. "Mis pedidos" sigue cargando: el límite solo aplica a comprar.
5. **La vista se atrasa.** `docker compose stop history-projector` y compra. La compra se acepta y la saga termina (míralo en el detalle), pero "Mis pedidos" no la muestra: el `waitMs` vence. Levántalo de nuevo y aparece sola. Eso es la consistencia eventual del lado de lectura.
6. **Un servicio cambia de IP.** Docker suele devolverle la misma IP a un contenedor recreado, así que hay que forzarlo: un contenedor de relleno ocupa la IP que deja orders.

   ```bash
   docker compose rm -sf orders
   docker run -d --rm --network lab22-integrador_default alpine sleep 300
   docker compose up -d orders
   ```

   Recarga la tienda: el gateway encuentra la IP nueva en ≤10 s. Quita `UpstreamDnsConfig`, reconstruye el gateway, repite, y mira cuánto tarda.
7. **Muestreo en prod.** Levanta prod, haz 100 peticiones a `http://localhost:3200/api/catalog` y busca sus `X-Trace-Id` en Tempo: aparece más o menos 1 de cada 10.

## Costo y cuándo NO usarlo

- **8 GB de RAM y 16 contenedores** para una tienda de 6 productos. Cada pieza se puede justificar sola; juntas son mucha operación: versiones, alertas, backups de 3 bases y un broker.
- **Depurar exige la traza.** Sin observabilidad este sistema sería una caja negra: es lo primero que se monta, no lo último.
- **La consistencia eventual se ve en la interfaz.** Hay que diseñarla (202, estados "en proceso", read-your-writes). Un monolito con una transacción no tiene ese problema.

Elige esta forma cuando haya **equipos** que necesiten desplegar por separado y un flujo que de verdad cruce dominios. Antes de eso, empieza por el lab 04 y extrae servicios cuando duela.

## Ejercicio

Marketing quiere **"Lo más vendido esta semana"** en la portada. Decide antes de escribir código:

- ¿De dónde salen los datos? ¿Consultas a orders, agregas un endpoint a history-api o creas otra proyección?
- ¿Cómo se entera cuando un pedido se rechaza después de contarlo?
- ¿Hace falta caché? ¿Cómo lo sabrías?

<details><summary>Pista</summary>

Otra **proyección** suscrita a `orders.events`, con su propio *consumer group*: suma en `OrderStatusChanged` con `APPROVED` (no en `OrderPlaced`, que puede terminar rechazado). Necesita los ítems, que vienen en `OrderPlaced`: guárdalos hasta que llegue el estado final. orders no cambia. Caché solo si la métrica de latencia del endpoint lo pide: la proyección ya es una "caché" precalculada.
</details>

## Para profundizar

- Chris Richardson, *Microservices Patterns*: el libro entero es este lab.
- Sam Newman, *Monolith to Microservices*: cuándo **no** dar el paso.
- [OAuth 2.0 for Browser-Based Apps](https://datatracker.ietf.org/doc/draft-ietf-oauth-browser-based-apps/): PKCE, dónde guardar tokens y el patrón BFF.
- [OpenTelemetry: Sampling](https://opentelemetry.io/docs/concepts/sampling/): head sampling vs. tail sampling.
