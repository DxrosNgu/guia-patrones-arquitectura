package com.mercadoinventos.orders;

import io.temporal.activity.Activity;
import io.temporal.activity.ActivityInfo;
import io.temporal.client.WorkflowClient;
import io.temporal.failure.ApplicationFailure;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Las actividades: cada una es un comando del lab 17. Publica el comando en el topic del participante y
 * espera la respuesta. Lo demás (el plazo, los reintentos, recordar el resultado) lo hace Temporal.
 *
 * <p>Una clase por participante (las anidadas): la extensión registra cada clase una vez por cada interfaz de
 * actividades que implementa, y Temporal no acepta el mismo tipo de actividad dos veces.
 */
@ApplicationScoped
public class KafkaParticipants {

    private static final Logger LOG = Logger.getLogger(KafkaParticipants.class);

    private static final Set<String> REFUSALS =
        Set.of(Participants.STOCK_RESERVATION_FAILED, Participants.PAYMENT_FAILED, Participants.SHIPMENT_FAILED);

    private final CommandChannel channel;
    private final WorkflowClient temporal;

    KafkaParticipants(CommandChannel channel, WorkflowClient temporal) {
        this.channel = channel;
        this.temporal = temporal;
    }

    @ApplicationScoped
    public static class Inventory implements Participants.Inventory {

        private final KafkaParticipants kafka;

        Inventory(KafkaParticipants kafka) {
            this.kafka = kafka;
        }

        @Override
        public String reserveStock(SagaOrder order) {
            return kafka.send("inventory.commands", "ReserveStock", order.id(), Map.of("items", itemsOf(order)));
        }

        @Override
        public String releaseStock(String orderId) {
            return kafka.send("inventory.commands", "ReleaseStock", orderId, Map.of());
        }
    }

    @ApplicationScoped
    public static class Payments implements Participants.Payments {

        private final KafkaParticipants kafka;

        Payments(KafkaParticipants kafka) {
            this.kafka = kafka;
        }

        @Override
        public String chargePayment(SagaOrder order) {
            return kafka.send("payments.commands", "ChargePayment", order.id(),
                Map.of("customerId", order.customerId(), "total", order.total(), "currency", order.currency()));
        }

        @Override
        public String refundPayment(String orderId) {
            return kafka.send("payments.commands", "RefundPayment", orderId, Map.of());
        }
    }

    @ApplicationScoped
    public static class Shipping implements Participants.Shipping {

        private final KafkaParticipants kafka;

        Shipping(KafkaParticipants kafka) {
            this.kafka = kafka;
        }

        @Override
        public String scheduleShipment(SagaOrder order) {
            return kafka.send("shipping.commands", "ScheduleShipment", order.id(), Map.of("items", itemsOf(order)));
        }
    }

    String send(String topic, String command, String orderId, Map<String, ?> payload) {
        ActivityInfo info = Activity.getExecutionContext().getInfo();
        if (info.getAttempt() > 1) {
            tellWorkflow(info.getWorkflowId(), command, info.getAttempt());
        }
        // Se espera un segundo más que el plazo de Temporal: si no hay respuesta, el intento lo vence Temporal
        // (TimeoutFailure) y no esta espera.
        Duration wait = info.getStartToCloseTimeout().plusSeconds(1);
        Envelope reply = channel.request(topic, command, orderId, payload, wait)
            .orElseThrow(() -> ApplicationFailure.newFailure("Sin respuesta a " + command, "NoReply"));
        String reason = text(reply, "reason");
        if (REFUSALS.contains(reply.type())) {
            // Un "no" del participante es una respuesta, no una falla: reintentarlo no lo cambia.
            throw ApplicationFailure.newNonRetryableFailure(reason != null ? reason : "", reply.type());
        }
        String tracking = text(reply, "trackingCode");
        return tracking != null ? tracking : "";
    }

    /**
     * Temporal reintenta por su cuenta y el workflow no se entera. Este aviso es solo para la línea de tiempo
     * de la UI del lab; la UI de Temporal ya muestra el intento en "Pending Activities".
     */
    private void tellWorkflow(String workflowId, String command, int attempt) {
        try {
            temporal.newWorkflowStub(OrderSaga.class, workflowId).retrying(command, attempt);
        } catch (RuntimeException e) {
            LOG.debugf("No pude avisar el reintento de %s a %s: %s", command, workflowId, e.getMessage());
        }
    }

    private static List<Map<String, Object>> itemsOf(SagaOrder order) {
        return order.items().stream().map(i -> Map.<String, Object>of("sku", i.sku(), "quantity", i.quantity())).toList();
    }

    private static String text(Envelope reply, String field) {
        var node = reply.payload().get(field);
        return node == null || node.isNull() ? null : node.asText();
    }
}
