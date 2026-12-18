package com.mercadoinventos.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mercadoinventos.orders.SagaView.Entry;
import com.mercadoinventos.orders.SagaView.State;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** La matriz de casos del lab 17, contra un servidor de Temporal en memoria y participantes falsos. */
class OrderSagaWorkflowTest {

    private static final String QUEUE = "test";

    private TestWorkflowEnvironment env;
    private WorkflowClient client;
    private final FakeParticipants participants = new FakeParticipants();

    @BeforeEach
    void start() {
        env = TestWorkflowEnvironment.newInstance();
        Worker worker = env.newWorker(QUEUE);
        worker.registerWorkflowImplementationTypes(OrderSagaWorkflow.class);
        worker.registerActivitiesImplementations(participants);
        env.start();
        client = env.getWorkflowClient();
    }

    @AfterEach
    void stop() {
        participants.releaseAll();
        env.close();
    }

    @Test
    void s1_happy_path() {
        OrderSaga saga = place(3);

        assertThat(result(saga)).isEqualTo(State.APPROVED);
        assertThat(participants.calls).containsExactly("ReserveStock", "ChargePayment", "ScheduleShipment");
        assertThat(saga.view().timeline()).extracting(Entry::eventType)
            .containsExactly("OrderCreated", "StockReserved", "PaymentCompleted", "ShipmentScheduled", "SagaApproved");
        assertThat(saga.view().timeline().get(3).description()).contains("TRK-1");
        assertThat(saga.view().status()).isEqualTo("APPROVED");
    }

    @Test
    void s2_out_of_stock_rejects_without_compensating() {
        participants.on("ReserveStock", FakeParticipants.refuse(Participants.STOCK_RESERVATION_FAILED, "INV-002 agotado"));

        OrderSaga saga = place(3);

        assertThat(result(saga)).isEqualTo(State.REJECTED);
        assertThat(participants.calls).containsExactly("ReserveStock");
        assertThat(saga.view().timeline()).extracting(Entry::description).contains("Inventario no tiene stock (INV-002 agotado)");
    }

    @Test
    void s3_payment_refused_releases_the_stock_only() {
        participants.on("ChargePayment", FakeParticipants.refuse(Participants.PAYMENT_FAILED, "fondos insuficientes"));

        OrderSaga saga = place(3);

        assertThat(result(saga)).isEqualTo(State.REJECTED);
        assertThat(participants.calls).containsExactly("ReserveStock", "ChargePayment", "ReleaseStock");
    }

    @Test
    void s4_after_the_pivot_it_retries_beyond_max_attempts_instead_of_compensating() {
        participants.on("ScheduleShipment", FakeParticipants.failTimes(4));

        OrderSaga saga = place(2);

        assertThat(result(saga)).isEqualTo(State.APPROVED);
        assertThat(participants.count("ScheduleShipment")).isEqualTo(5);
        assertThat(participants.calls).doesNotContain("ReleaseStock", "RefundPayment");
    }

    @Test
    void s5_shipment_refused_undoes_stock_and_payment() {
        participants.on("ScheduleShipment", FakeParticipants.refuse(Participants.SHIPMENT_FAILED, "zona sin cobertura"));

        OrderSaga saga = place(3);

        assertThat(result(saga)).isEqualTo(State.CANCELLED);
        assertThat(participants.calls).contains("ReleaseStock", "RefundPayment");
        assertThat(saga.view().timeline()).extracting(Entry::eventType).contains("StockReleased", "PaymentRefunded");
        assertThat(saga.view().pendingCompensations()).isNull();
    }

    @Test
    void s6_a_lost_reply_is_retried_and_the_saga_goes_on() {
        participants.on("ChargePayment", FakeParticipants.failTimes(1));

        assertThat(result(place(3))).isEqualTo(State.APPROVED);
        assertThat(participants.count("ChargePayment")).isEqualTo(2);
    }

    @Test
    void s13_a_participant_that_never_answers_expires_the_saga_and_compensates() {
        participants.on("ChargePayment", FakeParticipants.failTimes(Integer.MAX_VALUE));

        OrderSaga saga = place(3);

        assertThat(result(saga)).isEqualTo(State.EXPIRED);
        assertThat(participants.count("ChargePayment")).isEqualTo(3);
        assertThat(participants.calls).contains("ReleaseStock", "RefundPayment");
        assertThat(saga.view().timeline()).extracting(Entry::description)
            .contains("⌛ El participante no respondió tras 3 intentos: se abandona la saga y se compensa");
    }

    @Test
    void the_step_timeout_is_enforced_by_temporal() {
        // Sin respuesta de verdad: la actividad se queda esperando y Temporal vence el intento.
        participants.on("ReserveStock", FakeParticipants.hang());

        assertThat(result(place(2))).isEqualTo(State.EXPIRED);
        assertThat(participants.count("ReserveStock")).isEqualTo(2);
        assertThat(participants.calls).contains("ReleaseStock").doesNotContain("ChargePayment");
    }

    @Test
    void s11_cancelling_while_charging_undoes_both_steps() {
        CountDownLatch payment = participants.block("ChargePayment");
        OrderSaga saga = place(3);
        waitFor(() -> saga.view().sagaState() == State.CHARGING);

        SagaView afterCancel = saga.cancel();
        payment.countDown();

        assertThat(afterCancel.sagaState()).isEqualTo(State.COMPENSATING);
        assertThat(result(saga)).isEqualTo(State.CANCELLED);
        assertThat(participants.calls).contains("ReleaseStock", "RefundPayment").doesNotContain("ScheduleShipment");
        assertThat(saga.view().timeline()).extracting(Entry::eventType).contains("OrderCancelled");
    }

    @Test
    void after_the_pivot_the_update_is_rejected_and_the_saga_goes_on() {
        CountDownLatch shipment = participants.block("ScheduleShipment");
        OrderSaga saga = place(3);
        waitFor(() -> saga.view().sagaState() == State.SCHEDULING_SHIPMENT);

        assertThatThrownBy(saga::cancel).isInstanceOf(WorkflowUpdateException.class)
            .cause().hasMessageContaining("No se puede cancelar en SCHEDULING_SHIPMENT");
        shipment.countDown();

        assertThat(result(saga)).isEqualTo(State.APPROVED);
        assertThat(saga.view().timeline()).extracting(Entry::eventType).doesNotContain("OrderCancelled");
    }

    @Test
    void retries_and_ignored_replies_show_up_in_the_timeline() {
        CountDownLatch payment = participants.block("ChargePayment");
        OrderSaga saga = place(3);
        waitFor(() -> saga.view().sagaState() == State.CHARGING);

        saga.retrying("ChargePayment", 2);
        saga.replyIgnored("StockReserved");
        payment.countDown();
        result(saga);

        List<Entry> timeline = saga.view().timeline();
        assertThat(timeline).filteredOn(e -> e.eventType().equals("Timeout")).extracting(Entry::description)
            .containsExactly("⏱ Sin respuesta en 5s: Temporal reenvía ChargePayment (intento 2 de 3)");
        assertThat(timeline).filteredOn(e -> !e.applied()).extracting(Entry::description)
            .containsExactly("Respuesta ignorada: la saga estaba en CHARGING");
    }

    // ── piezas ───────────────────────────────────────────────────────────────────────────────────────

    private OrderSaga place(int maxAttempts) {
        SagaOrder order = SagaOrder.create("order-" + System.nanoTime(), "ana",
            List.of(new SagaOrder.Item("INV-001", 2, new BigDecimal("49.90"))), Instant.now(), Duration.ofSeconds(5),
            maxAttempts);
        OrderSaga saga = client.newWorkflowStub(OrderSaga.class,
            WorkflowOptions.newBuilder().setWorkflowId(order.id()).setTaskQueue(QUEUE).build());
        WorkflowClient.start(saga::run, order);
        return saga;
    }

    private static State result(OrderSaga saga) {
        try {
            return WorkflowStub.fromTyped(saga).getResult(30, TimeUnit.SECONDS, State.class);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("La saga no terminó en 30 s", e);
        }
    }

    private static void waitFor(Supplier<Boolean> condition) {
        long until = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < until) {
            if (condition.get()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("No ocurrió a tiempo");
    }

    /** Participantes de mentira: por defecto todos responden que sí, y cada caso cambia lo que necesita. */
    static class FakeParticipants implements Participants.Inventory, Participants.Payments, Participants.Shipping {

        interface Behavior {
            String answer(int attempt);
        }

        final List<String> calls = new CopyOnWriteArrayList<>();
        private final Map<String, Behavior> behaviors = new ConcurrentHashMap<>();
        private final Map<String, CountDownLatch> latches = new ConcurrentHashMap<>();

        static Behavior refuse(String type, String reason) {
            return attempt -> {
                throw ApplicationFailure.newNonRetryableFailure(reason, type);
            };
        }

        /** No responde los primeros {@code times} intentos (como una respuesta que no llega a tiempo). */
        static Behavior failTimes(int times) {
            return attempt -> {
                if (attempt <= times) {
                    throw ApplicationFailure.newFailure("Sin respuesta", "NoReply");
                }
                return "";
            };
        }

        static Behavior hang() {
            return attempt -> {
                try {
                    Thread.sleep(Duration.ofSeconds(30));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "";
            };
        }

        void on(String command, Behavior behavior) {
            behaviors.put(command, behavior);
        }

        CountDownLatch block(String command) {
            CountDownLatch latch = new CountDownLatch(1);
            latches.put(command, latch);
            return latch;
        }

        void releaseAll() {
            latches.values().forEach(CountDownLatch::countDown);
        }

        long count(String command) {
            return calls.stream().filter(command::equals).count();
        }

        private String call(String command, String defaultAnswer) {
            calls.add(command);
            CountDownLatch latch = latches.get(command);
            if (latch != null) {
                try {
                    latch.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            int attempt = io.temporal.activity.Activity.getExecutionContext().getInfo().getAttempt();
            Behavior behavior = behaviors.get(command);
            return behavior == null ? defaultAnswer : behavior.answer(attempt);
        }

        @Override
        public String reserveStock(SagaOrder order) {
            return call("ReserveStock", "");
        }

        @Override
        public String releaseStock(String orderId) {
            return call("ReleaseStock", "");
        }

        @Override
        public String chargePayment(SagaOrder order) {
            return call("ChargePayment", "");
        }

        @Override
        public String refundPayment(String orderId) {
            return call("RefundPayment", "");
        }

        @Override
        public String scheduleShipment(SagaOrder order) {
            return call("ScheduleShipment", "TRK-1");
        }
    }
}
