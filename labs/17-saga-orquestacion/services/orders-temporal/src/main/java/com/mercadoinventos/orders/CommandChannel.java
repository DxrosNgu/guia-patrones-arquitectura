package com.mercadoinventos.orders;

import io.smallrye.reactive.messaging.MutinyEmitter;
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.reactive.messaging.Channel;
import org.eclipse.microprofile.reactive.messaging.Message;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * El puente entre Temporal y los participantes del lab 17, que siguen hablando por Kafka: publica un comando
 * y espera SU respuesta en {@code saga.replies}.
 *
 * <p>La respuesta trae el id del pedido y su tipo ({@code PaymentCompleted}...), así que se sabe a qué
 * comando responde. Quién espera qué vive en MEMORIA: si este proceso se cae, la espera se pierde, pero la
 * actividad vence su plazo y Temporal la repite (reenvía el comando). Los participantes ya son idempotentes,
 * así que responden de nuevo lo que pasó. Con varias réplicas de orders, una respuesta podría llegar a una
 * réplica que no la espera: el comando tendría que llevar un id de correlación que el participante devuelva.
 */
@ApplicationScoped
public class CommandChannel {

    /** Publica un mensaje en un topic, con el id del pedido como key (así llegan en orden al participante). */
    @FunctionalInterface
    interface Publisher {
        void publish(String topic, String key, String json);
    }

    /** A qué comando responde cada tipo de respuesta. */
    static final Map<String, String> COMMAND_OF = Map.of(
        "StockReserved", "ReserveStock",
        "StockReservationFailed", "ReserveStock",
        "StockReleased", "ReleaseStock",
        "PaymentCompleted", "ChargePayment",
        "PaymentFailed", "ChargePayment",
        "PaymentRefunded", "RefundPayment",
        "ShipmentScheduled", "ScheduleShipment",
        "ShipmentFailed", "ScheduleShipment");

    private final Publisher publisher;
    private final Map<String, CompletableFuture<Envelope>> waiting = new ConcurrentHashMap<>();

    @Inject
    CommandChannel(@Channel("commands") MutinyEmitter<String> emitter) {
        this((topic, key, json) -> emitter.sendMessageAndAwait(Message.of(json).addMetadata(
            OutgoingKafkaRecordMetadata.<String>builder().withTopic(topic).withKey(key).build())));
    }

    CommandChannel(Publisher publisher) {
        this.publisher = publisher;
    }

    /**
     * Envía el comando y espera la respuesta. Vacío si no llegó a tiempo: entonces Temporal ya dio el intento
     * por perdido (su plazo es un poco más corto que {@code wait}) y lo repetirá.
     */
    Optional<Envelope> request(String topic, String command, String orderId, Map<String, ?> payload, Duration wait) {
        String key = key(orderId, command);
        CompletableFuture<Envelope> reply = new CompletableFuture<>();
        // Se anota ANTES de publicar: si la respuesta llega enseguida, ya hay alguien esperándola.
        // Un reintento reemplaza la espera del intento anterior: la respuesta es la misma para los dos.
        waiting.put(key, reply);
        try {
            publisher.publish(topic, orderId, Envelope.create(command, orderId, payload).toJson());
            return Optional.of(reply.get(wait.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } finally {
            waiting.remove(key, reply);
        }
    }

    /** Entrega una respuesta a quien la espera. {@code false}: nadie la esperaba (tarde, duplicada o fuera de orden). */
    boolean deliver(Envelope reply) {
        String command = COMMAND_OF.get(reply.type());
        if (command == null) {
            return false;
        }
        CompletableFuture<Envelope> waiter = waiting.remove(key(reply.orderId(), command));
        return waiter != null && waiter.complete(reply);
    }

    private static String key(String orderId, String command) {
        return orderId + "/" + command;
    }
}
