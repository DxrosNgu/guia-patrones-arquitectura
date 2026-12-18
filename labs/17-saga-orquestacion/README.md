# 17 · Saga por orquestación

> La misma saga del lab 16, pero con un **orquestador**: un componente que conoce el flujo completo, envía **comandos** a cada participante, espera sus **respuestas**, mide el tiempo y decide cuándo compensar.

**Patrones:** Saga · Orchestration · Saga Execution Coordinator · Command/Reply Channels · Compensating Transaction · Pivot Transaction · Timeout / Retry
**Stack:** Quarkus (orders con el orquestador, payments) · FastAPI (inventory, shipping) · React + TypeScript · **Infra:** PostgreSQL, Kafka · Temporal ([variante](#variante-la-misma-saga-con-temporal)) · **Tiempo estimado:** 2 h · **Requiere:** lab 16

![El caso S13 en la UI: timeouts, reintentos, la saga abandonada, las compensaciones y las respuestas tardías ignoradas](docs/ui.png)

*Caso S13: pagos no respondió. El orquestador reintentó `ChargePayment` 3 veces, abandonó la saga y compensó. Cuando pagos volvió, procesó los cobros encolados (el orquestador ignoró esas respuestas) y después el reembolso. Resultado: el dinero quedó `REFUNDED` y la saga `EXPIRED`. Todo es consistente.*

---

## El problema (que dejó el lab 16)

La coreografía funcionó, pero dejó tres huecos y un costo:

1. **Nadie mide el tiempo de la saga.** Si pagos no responde (S6) o no responde nunca (S13), el pedido queda en `STOCK_RESERVED` para siempre. Ningún servicio es responsable de darse cuenta.
2. **El flujo no está escrito en ningún lugar.** Para entender qué pasa cuando falla el envío, hay que leer cuatro servicios.
3. **Cancelar obligó a tres servicios a aprender sobre cancelaciones** (tablas `cancellations` en pagos, inventario y envíos).
4. Agregar un paso intermedio significa tocar varios servicios.

## El patrón: un orquestador

Un **orquestador** (en el libro de Chris Richardson, *Saga Execution Coordinator*) dirige la saga. Aquí vive dentro de `orders`, que es el servicio dueño del proceso "crear pedido":

```mermaid
sequenceDiagram
    participant O as Orquestador (orders)
    participant I as inventory
    participant P as payments
    participant S as shipping

    O->>I: ReserveStock (inventory.commands)
    I-->>O: StockReserved (saga.replies)
    O->>P: ChargePayment (payments.commands)
    Note over O: ⏱ 5 s sin respuesta → reenvía ChargePayment
    P-->>O: PaymentCompleted
    O->>S: ScheduleShipment (shipping.commands)
    S-->>O: ShipmentFailed
    O->>I: ReleaseStock
    O->>P: RefundPayment
    I-->>O: StockReleased
    P-->>O: PaymentRefunded
    Note over O: CANCELLED
```

Las diferencias con la coreografía, de un vistazo:

| | Coreografía (lab 16) | Orquestación (este lab) |
|---|---|---|
| Mensajes | **Eventos**: "esto pasó" (`StockReserved`) | **Comandos**: "haz esto" (`ReserveStock`) + **respuestas** |
| Topics | Uno por servicio (`inventory.events`…); cada uno escucha a varios | Uno de comandos por participante + `saga.replies` |
| Dónde está el flujo | Repartido en 4 servicios | En **un** archivo: [`OrderSagaOrchestrator.java`](services/orders/src/main/java/com/mercadoinventos/orders/OrderSagaOrchestrator.java) |
| Qué sabe cada participante | Qué eventos de otros le importan | **Nada** de los otros: solo sus comandos |
| Cancelaciones | Inventario, pagos y envíos las recuerdan | Solo el orquestador. Los participantes reciben `ReleaseStock` / `RefundPayment` |
| Timeouts | Nadie | El orquestador: reintenta, abandona y compensa |
| Estado de la saga | Inferido por pedidos a partir de eventos | **Persistido** en `saga_instance` |
| Punto único de falla | No hay | El orquestador (mitigado: su estado está en la base, ver S10) |

### La máquina de estados

```
RESERVING_STOCK ──StockReserved──▶ CHARGING ──PaymentCompleted──▶ SCHEDULING_SHIPMENT ──ShipmentScheduled──▶ APPROVED
     │                                │ (PIVOTE)                        │
     └─StockReservationFailed─▶ REJECTED  └─PaymentFailed─▶ COMPENSATING ─▶ REJECTED
                                                                      └─ShipmentFailed─▶ COMPENSATING ─▶ CANCELLED
```

`COMPENSATING` sabe **qué** compensaciones esperan respuesta (`pendingCompensations`) y a qué estado final ir cuando terminen (`outcome`).

### Las reglas del tiempo

Un *scheduler* revisa cada segundo las sagas cuyo paso no respondió a tiempo (`saga.step-timeout`, por defecto 5 s):

| Dónde está la saga | Qué hace el orquestador al vencer el plazo | Por qué |
|---|---|---|
| Antes del pivote (`RESERVING_STOCK`, `CHARGING`) | Reenvía el comando, hasta `saga.max-attempts` (3). Después **abandona** y compensa → `EXPIRED` | Todavía se puede deshacer todo |
| Después del pivote (`SCHEDULING_SHIPMENT`) | Reenvía **para siempre**. Nunca compensa por timeout | Ya se cobró: la saga debe avanzar |
| `COMPENSATING` | Reenvía las compensaciones pendientes **para siempre** | Una compensación tiene que terminar sí o sí |

Esto solo es seguro porque **reenviar un comando no tiene efectos dobles**:
- Pagos busca si ya cobró ese pedido y **responde lo que pasó** (reconciliación), en lugar de cobrar otra vez ([`PaymentsParticipant.java`](services/payments/src/main/java/com/mercadoinventos/payments/PaymentsParticipant.java)).
- Inventario y envíos hacen lo mismo con la reserva y el envío.
- Cada comando a un participante usa el id del pedido como key, así que llegan **en orden**: un `RefundPayment` nunca se adelanta a su `ChargePayment`.

## Levántalo

```bash
cd labs/17-saga-orquestacion
docker compose up --build -d
```

Abre **http://localhost:3000**: escenarios, controles de caos para pagos (lento) y para el transportista, y la línea de tiempo de cada saga.

```bash
./smoke.sh     # reproduce los casos de la matriz (≈ 4 min; mejor con el lab recién levantado)
```

Puertos: orders 8102 · inventory 8103 · payments 8104 · shipping 8105 · Kafka UI 8090. Peticiones listas en [`requests.http`](requests.http).

Para limpiar: `docker compose down -v`.

## Rómpelo: la matriz de casos, ahora con orquestador

| # | Caso | Cómo provocarlo | Qué deberías ver |
|---|---|---|---|
| **S1** | Camino feliz | UI → **S1** | `ReserveStock → ChargePayment → ScheduleShipment` → **Aprobado** |
| **S2** | Sin stock | UI → **S2** | **Rechazado** sin compensar |
| **S3** | Pago rechazado | UI → **S3** | El orquestador envía `ReleaseStock` y espera `StockReleased` → **Rechazado** |
| **S4** | Transportista caído | Transportista **Caído** + S1 | `⏱ Envíos no responde: después del pivote se REINTENTA, no se compensa`. Vuelve a **Funciona** → **Aprobado** |
| **S5** | Rechazo definitivo | Transportista **Rechaza** + S1 | `ReleaseStock` + `RefundPayment` → **Cancelado**. El pago queda `REFUNDED` |
| **S6** | Pago lento (timeout) | Pagos **Lento (8 s)** + S1 | `⏱ Sin respuesta en 5s: se reenvía ChargePayment (intento 2 de 3)`. Pagos reconcilia: **un** cobro y **Aprobado** |
| **S7** | Respuesta duplicada | `scripts/replay.sh saga.replies <id> StockReserved` | El inbox del orquestador la descarta: un solo `ChargePayment` |
| **S8** | Respuesta fuera de orden | `docker compose stop inventory`, lanza S1 (queda en `RESERVING_STOCK`) y ejecuta `scripts/publish.sh saga.replies PaymentCompleted <id>` | `Respuesta ignorada: la saga estaba en RESERVING_STOCK` |
| **S9** | Falla una compensación | Pagos **Lento** + S1, cancela, y apaga `payments` | El orquestador reenvía `RefundPayment` hasta que pagos vuelva (`⏱ Compensación sin respuesta`) |
| **S10** | Se cae el orquestador | Pagos **Lento** + S1 y `docker compose stop orders`; espera 10 s; `docker compose start orders` | El orquestador lee `saga_instance` y la saga sigue donde estaba → **Aprobado** |
| **S11** | Cancelar durante el cobro | Pagos **Lento** + S1, y **Cancelar** mientras dice *Cobrando* | `ReleaseStock` + `RefundPayment` (por si el cobro ya ocurrió). El `PaymentCompleted` tardío se ignora → **Cancelado** |
| **S12** | Dos sagas, una unidad | UI → **S12** | Una **Aprobada** y otra **Rechazada**. El stock nunca es negativo |
| **S13** | Un participante nunca responde | `docker compose stop payments` + S1 | 3 intentos → `⌛ … se abandona la saga y se compensa`. Al volver pagos: **Expirado** (la captura de arriba) |

Los casos S6, S10 y S13 **no tenían solución** en la coreografía. Son la razón de ser del orquestador.

### Mira la diferencia en el código

- En el lab 16, [`inventory/app/saga.py`](../16-saga-coreografia/services/inventory/app/saga.py) escucha `OrderCreated`, `PaymentFailed`, `ShipmentFailed` y `OrderCancelled`, y recuerda cancelaciones.
- Aquí, [`inventory/app/saga.py`](services/inventory/app/saga.py) solo conoce `ReserveStock` y `ReleaseStock`. **No sabe que existen pagos ni envíos.**
- Toda esa lógica se mudó a **un** lugar: [`OrderSagaOrchestrator.java`](services/orders/src/main/java/com/mercadoinventos/orders/OrderSagaOrchestrator.java).

## ¿Qué cambia en dev y prod?

- **Plazos según el negocio.** 5 s y 3 intentos sirven para ver el patrón. En prod, el plazo del cobro depende de la pasarela real (pueden ser minutos) y conviene un *backoff* creciente entre reintentos.
- **Alertas por sagas viejas:** `COMPENSATING` o `SCHEDULING_SHIPMENT` por más de X minutos. Ahora es una consulta directa a `saga_instance`, mucho más fácil que en la coreografía.
- **Alta disponibilidad del orquestador:** varias réplicas pueden convivir porque el *scheduler* usa `FOR UPDATE SKIP LOCKED` y cada respuesta toma un lock de la fila de su saga.
- **Versionado de sagas:** si cambias el flujo, las sagas en curso tienen que terminar con la versión vieja. Los motores de workflow resuelven esto de serie.

### ¿Y un motor de workflows?

Lo que este lab construye a mano (estado persistido, timeouts, reintentos, compensaciones) es lo que ofrecen motores como **Temporal**, **Camunda** o **AWS Step Functions**. Hacerlo a mano primero sirve para **entender** qué hace el motor por ti. Al final del lab está [la misma saga con Temporal](#variante-la-misma-saga-con-temporal), con los mismos participantes y el mismo `smoke.sh`.

## Costo y cuándo NO usarlo

- **Un componente más que puede fallar**, aunque su estado persistido lo mitiga (S10).
- **Riesgo de "orquestador gordo"**: que la lógica de negocio de los participantes termine en el orquestador. El orquestador decide el **orden** y las **compensaciones**. Cómo se reserva o cómo se cobra sigue siendo de cada servicio.
- **Acoplamiento al orquestador**: los participantes no dependen entre sí, pero todos dependen de sus comandos.

**Coreografía o orquestación:**
- Coreografía para flujos cortos (2 o 3 pasos) y estables, donde la autonomía de los equipos importa más que la visibilidad.
- Orquestación para flujos con más pasos, ramas, timeouts, cancelaciones o cambios frecuentes. Muchos sistemas usan las dos: orquestación **dentro** de un dominio y eventos **entre** dominios.

## Ejercicio

Agrega un paso de **verificación antifraude** entre la reserva y el cobro: un comando `CheckFraud` a un participante nuevo, que responde `FraudCheckPassed` o `FraudDetected`.

- ¿Cuántos archivos tocaste? Compáralo con lo que habría costado en la coreografía (ejercicio del lab 16).
- ¿El nuevo paso es compensable? ¿Qué pasa si no responde?

<details><summary>Pista</summary>

En el orquestador:
1. Un estado nuevo `CHECKING_FRAUD` entre `RESERVING_STOCK` y `CHARGING`.
2. Un `case` en `on(...)` y otro en `commandOf(...)`.
3. Un `send` al topic del nuevo participante.

Ningún participante existente cambia. Si el antifraude no responde, aplica la regla "antes del pivote": reintentar y luego abandonar.
</details>

## Variante: la misma saga con Temporal

Esta variante reemplaza **solo** `orders` por [`services/orders-temporal`](services/orders-temporal/): el orquestador pasa a ser un *workflow* de [Temporal](https://temporal.io/), y Temporal guarda su estado, sus plazos y sus reintentos. Inventario, pagos, envíos, los topics de Kafka, la UI y `smoke.sh` **no cambian**. El mismo `smoke.sh`, sin tocarlo, pasa contra las dos versiones.

![El caso S13 en la UI de Temporal: ChargePayment con tres intentos vencidos, la compensación ReleaseStock y RefundPayment reintentado hasta que pagos volvió](docs/temporal-s13.png)

*Caso S13 en la UI de Temporal. `ChargePayment` tuvo 3 intentos y los tres vencieron (naranja), así que la saga se abandonó. `ReleaseStock` se confirmó enseguida. `RefundPayment` se reintentó hasta que pagos volvió. Las marcas violetas son las señales que alimentan la línea de tiempo de la UI del lab.*

### Levántala

```bash
cd labs/17-saga-orquestacion
docker compose down -v      # si estaba levantado el orquestador hecho a mano
export COMPOSE_FILE=compose.yaml:compose.override.yaml:compose.temporal.yaml
docker compose up --build -d
./smoke.sh                  # el mismo de arriba (≈ 2 min)
```

Con `COMPOSE_FILE`, **todos** los `docker compose` de esa terminal usan la variante, también los `stop`/`start` del smoke. Para volver al orquestador hecho a mano: `docker compose down -v` y `unset COMPOSE_FILE`.

- **UI del lab:** http://localhost:3000, igual que antes.
- **UI de Temporal:** http://localhost:8233. Cada saga es un workflow cuyo id es el del pedido.
- **Desde la terminal**, con la CLI de Temporal que trae el contenedor:

```bash
docker compose exec temporal temporal workflow list --address 127.0.0.1:7233
docker compose exec temporal temporal workflow show --address 127.0.0.1:7233 -w <id del pedido>       # la historia, evento por evento
docker compose exec temporal temporal workflow describe --address 127.0.0.1:7233 -w <id del pedido>   # incluye el intento actual de cada actividad
docker compose exec temporal temporal workflow query --address 127.0.0.1:7233 -w <id del pedido> --type view
```

> ⚠️ **Si la UI de Temporal se queda en blanco.** En el Chromium con el que se probó la guía pasa con todas las versiones probadas de la UI (2.42 a 2.50). Su política de seguridad (CSP) autoriza solo su script inicial, y ese script carga el resto con `import()`, que Chromium bloquea (la consola dice `violates the following Content Security Policy directive`). La captura de arriba se tomó con la CSP desactivada en el navegador de prueba. Si te pasa, la CLI muestra lo mismo.

### El flujo, de arriba abajo

En el orquestador hecho a mano, cada respuesta entra por `on(...)` y un `switch` decide según el estado guardado en la tabla. Aquí el flujo es el método [`run()`](services/orders-temporal/src/main/java/com/mercadoinventos/orders/OrderSagaWorkflow.java), que se lee como código secuencial:

```java
try {
    step(State.RESERVING_STOCK, () -> inventory.reserveStock(order));
} catch (StepFailed failed) {
    // Sin stock: no hay nada que deshacer. Sin respuesta o cancelado: quizá se reservó, así que se libera.
    return failed.refused() ? finish(State.REJECTED) : compensate(failed.outcome(), RELEASE_STOCK);
}
try {
    step(State.CHARGING, () -> payments.chargePayment(order));        // el PIVOTE
} catch (StepFailed failed) {
    return failed.refused()
        ? compensate(State.REJECTED, RELEASE_STOCK)
        : compensate(failed.outcome(), RELEASE_STOCK, REFUND_PAYMENT);
}
try {
    step(State.SCHEDULING_SHIPMENT, () -> shipping.scheduleShipment(order));   // reintentos sin límite
} catch (StepFailed failed) {
    return compensate(State.CANCELLED, RELEASE_STOCK, REFUND_PAYMENT);
}
return finish(State.APPROVED);
```

Cada comando del lab (`ReserveStock`, `ChargePayment`…) es una **actividad**: el código que puede fallar o tardar. Temporal le pone el plazo y la reintenta según sus `ActivityOptions`:

```java
ActivityOptions.newBuilder()
    .setStartToCloseTimeout(Duration.ofSeconds(5))   // sin respuesta en 5 s → intento perdido
    .setRetryOptions(RetryOptions.newBuilder()
        .setMaximumAttempts(3)                       // antes del pivote; 0 (sin límite) después y al compensar
        .build())
```

### Qué reemplaza Temporal

| | A mano ([`orders`](services/orders/)) | Con Temporal ([`orders-temporal`](services/orders-temporal/)) |
|---|---|---|
| Estado de la saga | Tabla `saga_instance` | La historia del workflow, en Temporal. `orders` ya no tiene base de datos |
| Timeouts | Un *scheduler* que cada segundo busca `deadline < now` con `FOR UPDATE SKIP LOCKED` | `setStartToCloseTimeout` en la actividad |
| Reintentos | `attempts++` y reenviar desde el scheduler | `RetryOptions` |
| Enviar comandos | Outbox + relay, para no perder un comando si Kafka falla | Una actividad que publica: si Kafka falla, Temporal la reintenta |
| Respuestas duplicadas o fuera de orden (S7, S8) | Inbox (`processed_messages`) y comparar con el estado | Si nadie espera esa respuesta, se ignora |
| Cancelar (S11) | `cancel()` con lock de la fila | Un **update** con validador: después del pivote responde `409` y no queda nada en la historia |
| Ver una saga | `SELECT` | Una **query** al workflow |
| Se cae `orders` (S10) | Al volver, el scheduler encuentra la saga en la tabla | Al volver, el worker vuelve a ejecutar `run()` y Temporal le entrega los resultados ya guardados, sin repetir los pasos |

Esa última fila explica la regla de oro de un workflow: el código tiene que ser **determinista**, porque Temporal lo vuelve a ejecutar para reconstruir el estado. Nada de `Instant.now()`, `UUID.randomUUID()` ni llamadas de red dentro de `run()`: para eso están `Workflow.currentTimeMillis()` y las actividades. Por lo mismo, los plazos viajan en el pedido ([`SagaOrder`](services/orders-temporal/src/main/java/com/mercadoinventos/orders/SagaOrder.java)) y no se leen de la configuración.

Los tests ([`OrderSagaWorkflowTest`](services/orders-temporal/src/test/java/com/mercadoinventos/orders/OrderSagaWorkflowTest.java)) corren la matriz contra un servidor de Temporal **en memoria** con participantes falsos: sin Docker ni Kafka, en unos 20 s.

### Lo que apareció al probarla

1. **No es menos código: es otro código.** La lógica de la saga ocupa 265 líneas: el workflow y sus interfaces, sin contar comentarios. El orquestador hecho a mano ocupa 399, más tres tablas. Pero los participantes siguen hablando por Kafka, y el puente que publica un comando y espera su respuesta ([`CommandChannel`](services/orders-temporal/src/main/java/com/mercadoinventos/orders/CommandChannel.java), [`KafkaParticipants`](services/orders-temporal/src/main/java/com/mercadoinventos/orders/KafkaParticipants.java) y [`Replies`](services/orders-temporal/src/main/java/com/mercadoinventos/orders/Replies.java)) suma 195 líneas. Temporal rinde más cuando los participantes son **workers de Temporal**: entonces el puente desaparece (ver el ejercicio).
2. **Quién espera qué respuesta vive en memoria.** La respuesta trae el id del pedido y su tipo, pero no a qué intento responde. Si `orders` se cae, la espera se pierde. No pasa nada grave: el intento vence, Temporal lo repite, y los participantes, que son idempotentes, responden otra vez. Con **varias réplicas** de `orders`, en cambio, no alcanza: una respuesta podría llegar a la réplica que no la espera. El comando tendría que llevar un id de correlación que el participante devuelva.
3. **Entre un intento y el siguiente, nadie espera** (1 s). Una respuesta que cae justo ahí se ignora, y el intento siguiente la vuelve a pedir. En el caso S13 se ve un `PaymentRefunded` ignorado que se confirma en el intento siguiente.
4. **El workflow no se entera de los reintentos.** Temporal reintenta la actividad por su cuenta. Para que la UI del lab muestre `⏱ Sin respuesta en 5s: Temporal reenvía ChargePayment (intento 2 de 3)`, la actividad avisa al workflow con una **señal**. En la UI de Temporal se ve sin eso, en *Pending Activities*.
5. **Una saga terminada no recibe señales.** Una respuesta que llega después del final (S13, cuando pagos vuelve) queda solo en el log de `orders`. El orquestador hecho a mano también la anotaba en la línea de tiempo.
6. **La extensión de Quarkiverse.** La 4.x pide Quarkus 4, así que se usa la 1.0.2, que funciona con el Quarkus 3.40 de la guía. Además registra cada clase de actividades una vez **por cada interfaz** que implementa. Con una sola clase para los tres participantes, Temporal rechazó `ReleaseStock` por repetido: por eso hay una clase por participante.
7. **Temporal también se puede caer.** Mientras no está, la API de `orders` no responde y no arrancan sagas nuevas, pero las que estaban en curso no se pierden. Probado con pagos lento: la saga en `CHARGING`, `docker compose stop temporal`, 10 s, `docker compose start temporal` → `APPROVED`. Su historia vive en el volumen `temporal-data`.

### Rómpela

Además de la matriz de arriba:

1. **Temporal caído a mitad de una saga.** Pagos **Lento (8 s)**, lanza S1, y mientras dice *Cobrando*: `docker compose stop temporal`. Espera 10 s y `docker compose start temporal`. La saga sigue donde estaba (punto 7).
2. **La historia de S10.** Repite S10 (`docker compose stop orders` a mitad del cobro) y abre la saga con `temporal workflow show`. Entre el `ActivityTaskScheduled` del cobro y la vuelta de `orders` no hay **ningún** evento: mientras espera, la saga no ocupa nada. El intento que se perdió con la caída tampoco aparece aparte. Con `--output json`, el `ActivityTaskStarted` del intento que sí terminó dice `attempt: 2` y `lastFailure: activity StartToClose timeout`.
3. **Cancelar tarde.** `curl -X POST localhost:8102/api/orders/<id>/cancel` cuando la saga ya pasó el pivote: `409`. Con `temporal workflow show`, comprueba que ese intento no quedó en la historia: lo rechazó el validador antes de entrar.

### Costo y cuándo NO usarla

- **Un servidor más.** El de este lab (`start-dev`) es de desarrollo: un proceso con SQLite. En prod hace falta un clúster con su base de datos (Postgres, Cassandra) o Temporal Cloud.
- **Un modelo nuevo que aprender:** determinismo, versionado de workflows (cambiar `run()` con sagas en curso exige `Workflow.getVersion`) y el tamaño de la historia en sagas muy largas.
- **Conviene** con muchas sagas, con flujos largos (horas o días, con timers que sobreviven a cualquier caída) o si el equipo ya opera Temporal. Para una saga de tres pasos, el orquestador hecho a mano es suficiente y más transparente.

### Ejercicio

Haz que **pagos** sea un worker de Temporal: que tome sus actividades de su propia cola de tareas (`payments`), y que el workflow las llame con `ActivityOptions.setTaskQueue("payments")`.

- ¿Qué parte del puente con Kafka desaparece para pagos? ¿Sigue haciendo falta el topic `payments.commands`?
- ¿Quién hace ahora la reconciliación de S6 (un cobro repetido)?

## Para profundizar

- Chris Richardson, *Microservices Patterns*, cap. 4: sagas orquestadas.
- Bernd Ruecker, *Practical Process Automation* (O'Reilly): orquestación vs. coreografía en la práctica.
- [Temporal](https://temporal.io/) y [Camunda](https://camunda.com/): motores de workflow durables.
- [Temporal Java SDK](https://github.com/temporalio/sdk-java) y la [extensión de Quarkus](https://github.com/quarkiverse/quarkus-temporal), en GitHub.
