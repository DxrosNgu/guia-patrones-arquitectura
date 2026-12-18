package com.mercadoinventos.orders;

import com.mercadoinventos.orders.SagaView.Entry;
import com.mercadoinventos.orders.SagaView.State;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.CanceledFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.CancellationScope;
import io.temporal.workflow.Functions;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import org.slf4j.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * La saga "crear pedido", escrita como código normal. Es el mismo flujo que {@code OrderSagaOrchestrator}
 * del lab 17, sin la tabla {@code saga_instance}, sin el scheduler que busca plazos vencidos, sin outbox y
 * sin inbox:
 *
 * <ul>
 *   <li><b>Estado persistido:</b> Temporal guarda la historia de cada paso. Si este proceso se cae, otro worker
 *       vuelve a ejecutar el método desde el principio, Temporal le entrega los resultados ya guardados sin
 *       repetir los pasos, y la saga sigue donde estaba (S10).</li>
 *   <li><b>Timeouts y reintentos:</b> son opciones de la actividad ({@link #options}). Temporal reenvía el
 *       comando si la respuesta no llega a tiempo (S6), hasta 3 veces antes del pivote (S13) y sin límite
 *       después y en las compensaciones (S4, S9).</li>
 *   <li><b>Compensaciones:</b> un {@code try/catch} por paso.</li>
 * </ul>
 *
 * <p>La regla de oro de un workflow: el código tiene que ser DETERMINISTA, porque Temporal lo vuelve a
 * ejecutar para reconstruir el estado. Nada de {@code Instant.now()}, {@code UUID.randomUUID()}, hilos ni
 * llamadas de red aquí: para eso están {@code Workflow.currentTimeMillis()} y las actividades.
 */
public class OrderSagaWorkflow implements OrderSaga {

    private static final Logger LOG = Workflow.getLogger(OrderSagaWorkflow.class);

    static final String RELEASE_STOCK = "ReleaseStock";
    static final String REFUND_PAYMENT = "RefundPayment";

    /** Lo que se anota cuando un participante dice que no. */
    private static final Map<String, String> REFUSALS = Map.of(
        Participants.STOCK_RESERVATION_FAILED, "Inventario no tiene stock",
        Participants.PAYMENT_FAILED, "Pagos rechazó el cobro",
        Participants.SHIPMENT_FAILED, "Envíos no puede despachar");

    private SagaOrder order;
    private State state = State.RESERVING_STOCK;
    private int attempts = 1;
    private Instant updatedAt;
    private boolean cancelRequested;
    private CancellationScope currentStep;
    private final List<String> pending = new ArrayList<>();
    private final List<Entry> timeline = new ArrayList<>();

    @Override
    public State run(SagaOrder order) {
        this.order = order;
        this.updatedAt = order.createdAt();
        // Antes del pivote, cada paso tiene `maxAttempts` intentos. Después, y al compensar, se reintenta sin límite.
        ActivityOptions beforePivot = options(order.stepTimeout(), order.maxAttempts());
        ActivityOptions untilItWorks = options(order.stepTimeout(), 0);
        Participants.Inventory inventory = Workflow.newActivityStub(Participants.Inventory.class, beforePivot);
        Participants.Payments payments = Workflow.newActivityStub(Participants.Payments.class, beforePivot);
        Participants.Shipping shipping = Workflow.newActivityStub(Participants.Shipping.class, untilItWorks);

        record("OrderCreated", "Pedido creado: Temporal inicia el workflow de la saga", true);

        try {
            step(State.RESERVING_STOCK, () -> inventory.reserveStock(order));
            record("StockReserved", "Inventario reservó el stock", true);
        } catch (StepFailed failed) {
            // Sin stock: no hay nada que deshacer. Sin respuesta o cancelado: quizá se reservó, así que se libera.
            return failed.refused() ? finish(State.REJECTED) : compensate(failed.outcome(), RELEASE_STOCK);
        }

        try {
            step(State.CHARGING, () -> payments.chargePayment(order));
            record("PaymentCompleted", "Pagos cobró (PIVOTE: desde aquí solo se avanza)", true);
        } catch (StepFailed failed) {
            // Pago rechazado: solo hay stock que liberar. Sin respuesta o cancelado: quizá se cobró, así que también se reembolsa.
            return failed.refused()
                ? compensate(State.REJECTED, RELEASE_STOCK)
                : compensate(failed.outcome(), RELEASE_STOCK, REFUND_PAYMENT);
        }

        try {
            String tracking = step(State.SCHEDULING_SHIPMENT, () -> shipping.scheduleShipment(order));
            record("ShipmentScheduled", "Envíos programó el despacho" + detail(tracking), true);
        } catch (StepFailed failed) {
            // Después del pivote solo se llega aquí si envíos RESPONDE que no: un timeout se reintenta para siempre.
            return compensate(State.CANCELLED, RELEASE_STOCK, REFUND_PAYMENT);
        }
        return finish(State.APPROVED);
    }

    // ── un paso: el comando, su plazo y sus reintentos los maneja Temporal ──────────────────────────

    private String step(State next, Functions.Func<String> activity) {
        if (cancelRequested) {
            throw StepFailed.CANCELLED;
        }
        moveTo(next);
        String[] result = new String[1];
        // Un scope propio por paso: así la cancelación del cliente interrumpe SOLO la espera de este paso.
        currentStep = Workflow.newCancellationScope(() -> {
            result[0] = activity.apply();
        });
        try {
            currentStep.run();
        } catch (ActivityFailure e) {
            throw explain(e);
        } catch (CanceledFailure e) {
            throw StepFailed.CANCELLED;
        } finally {
            currentStep = null;
        }
        if (cancelRequested) {
            // El paso terminó bien, pero el cliente canceló mientras tanto: hay que deshacerlo también.
            throw StepFailed.CANCELLED;
        }
        return result[0];
    }

    private StepFailed explain(ActivityFailure e) {
        if (e.getCause() instanceof CanceledFailure) {
            return StepFailed.CANCELLED;
        }
        if (e.getCause() instanceof ApplicationFailure refusal && REFUSALS.containsKey(refusal.getType())) {
            record(refusal.getType(), REFUSALS.get(refusal.getType()) + detail(refusal.getOriginalMessage()), true);
            return StepFailed.REFUSED;
        }
        // Se agotaron los intentos sin respuesta (el último falla con un TimeoutFailure de Temporal).
        record("Timeout", "⌛ El participante no respondió tras %d intentos: se abandona la saga y se compensa"
            .formatted(order.maxAttempts()), true);
        return StepFailed.NO_RESPONSE;
    }

    // ── compensar: en paralelo, y cada una se reintenta hasta que responda ─────────────────────────

    private State compensate(State outcome, String... compensations) {
        moveTo(State.COMPENSATING);
        pending.addAll(List.of(compensations));
        ActivityOptions untilItWorks = options(order.stepTimeout(), 0);
        Participants.Inventory inventory = Workflow.newActivityStub(Participants.Inventory.class, untilItWorks);
        Participants.Payments payments = Workflow.newActivityStub(Participants.Payments.class, untilItWorks);
        List<Promise<String>> confirmations = new ArrayList<>();
        for (String compensation : compensations) {
            Promise<String> done = switch (compensation) {
                case RELEASE_STOCK -> Async.function(inventory::releaseStock, order.id());
                case REFUND_PAYMENT -> Async.function(payments::refundPayment, order.id());
                default -> throw new IllegalArgumentException(compensation);
            };
            confirmations.add(done.thenApply(reply -> {
                pending.remove(compensation);
                record(RELEASE_STOCK.equals(compensation) ? "StockReleased" : "PaymentRefunded",
                    "↩️ Compensación confirmada: " + compensation, true);
                return reply;
            }));
        }
        Promise.allOf(confirmations).get();
        return finish(outcome);
    }

    private State finish(State outcome) {
        state = outcome;
        updatedAt = now();
        record("Saga" + outcome.name().charAt(0) + outcome.name().substring(1).toLowerCase(),
            "Saga terminada: " + outcome, true);
        LOG.info("🏁 Pedido {}: {}", order.id(), outcome);
        return outcome;
    }

    // ── lo que llega de afuera mientras la saga corre ────────────────────────────────────────────────

    @Override
    public SagaView view() {
        String status = state.isFinal() ? state.name() : "PENDING";
        return new SagaView(order.id(), order.customerId(), status, state, attempts,
            pending.isEmpty() ? null : String.join(",", pending), order.total(), order.currency(), order.items(),
            order.createdAt(), updatedAt, List.copyOf(timeline));
    }

    @Override
    public void validateCancel() {
        // Un validador no cambia nada: si lanza, Temporal rechaza el update y no queda en la historia.
        if (cancelRequested || (state != State.RESERVING_STOCK && state != State.CHARGING)) {
            throw new IllegalStateException(
                "No se puede cancelar en " + state + ": ya se pasó el pivote (el cobro) o la saga terminó");
        }
    }

    @Override
    public SagaView cancel() {
        cancelRequested = true;
        record("OrderCancelled", "El cliente canceló: el workflow compensa lo hecho", true);
        if (currentStep != null) {
            currentStep.cancel();
        }
        // Se responde cuando la compensación ya empezó, como en el orquestador hecho a mano.
        Workflow.await(() -> state == State.COMPENSATING || state.isFinal());
        return view();
    }

    @Override
    public void retrying(String command, int attempt) {
        if (order == null) {
            return;
        }
        attempts = attempt;
        String text = switch (state) {
            case RESERVING_STOCK, CHARGING -> "⏱ Sin respuesta en %ds: Temporal reenvía %s (intento %d de %d)"
                .formatted(order.stepTimeout().toSeconds(), command, attempt, order.maxAttempts());
            case SCHEDULING_SHIPMENT -> "⏱ Envíos no responde: después del pivote se REINTENTA, no se compensa (intento %d)"
                .formatted(attempt);
            case COMPENSATING -> "⏱ Compensación sin respuesta: se reenvía %s (intento %d)".formatted(command, attempt);
            default -> null;
        };
        if (text != null) {
            record("Timeout", text, true);
        }
    }

    @Override
    public void replyIgnored(String replyType) {
        if (order != null) {
            record(replyType, "Respuesta ignorada: la saga estaba en " + state, false);
        }
    }

    // ── piezas ───────────────────────────────────────────────────────────────────────────────────────

    /**
     * Plazo y reintentos de una actividad. Un intento sin respuesta en {@code timeout} se da por perdido y,
     * un segundo después, Temporal lo repite (reenvía el comando). {@code maxAttempts = 0}: sin límite.
     */
    static ActivityOptions options(Duration timeout, int maxAttempts) {
        return ActivityOptions.newBuilder()
            .setStartToCloseTimeout(timeout)
            .setRetryOptions(RetryOptions.newBuilder()
                .setInitialInterval(Duration.ofSeconds(1))
                .setBackoffCoefficient(1.0)
                .setMaximumAttempts(maxAttempts)
                .build())
            .build();
    }

    private void moveTo(State next) {
        state = next;
        attempts = 1;
        updatedAt = now();
    }

    private void record(String type, String description, boolean applied) {
        timeline.add(new Entry(timeline.size() + 1, now(), type, description, applied));
    }

    private static Instant now() {
        return Instant.ofEpochMilli(Workflow.currentTimeMillis());
    }

    private static String detail(String text) {
        return text == null || text.isBlank() ? "" : " (" + text + ")";
    }

    /** Por qué no se completó un paso. Solo se usa dentro de este workflow. */
    private static final class StepFailed extends RuntimeException {

        static final StepFailed REFUSED = new StepFailed(null);
        static final StepFailed NO_RESPONSE = new StepFailed(State.EXPIRED);
        static final StepFailed CANCELLED = new StepFailed(State.CANCELLED);

        private final State outcome;

        private StepFailed(State outcome) {
            super(null, null, false, false);
            this.outcome = outcome;
        }

        /** El participante respondió que no (sin stock, pago rechazado, envío imposible). */
        boolean refused() {
            return outcome == null;
        }

        /** Cómo termina la saga si no fue un "no": EXPIRED (nadie respondió) o CANCELLED (el cliente). */
        State outcome() {
            return outcome;
        }
    }
}
