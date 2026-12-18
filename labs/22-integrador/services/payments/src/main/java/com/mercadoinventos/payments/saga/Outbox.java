package com.mercadoinventos.payments.saga;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;

/**
 * Transactional Outbox (lab 15): el evento se guarda en la MISMA transacción que el cambio.
 *
 * <p>Lab 22: también guarda el {@code traceparent} de la traza en curso. El relay publica más tarde, desde
 * otro hilo y sin esa traza; sin esta columna, cada mensaje empezaría una traza nueva y la saga quedaría
 * partida en pedazos en Tempo.
 */
@ApplicationScoped
public class Outbox {

    private final EntityManager em;

    Outbox(EntityManager em) {
        this.em = em;
    }

    public void enqueue(String topic, Envelope event) {
        em.createNativeQuery("INSERT INTO outbox (id, topic, key, payload, traceparent) VALUES (?1, ?2, ?3, ?4, ?5)")
            .setParameter(1, event.eventId())
            .setParameter(2, topic)
            .setParameter(3, event.orderId())
            .setParameter(4, event.toJson())
            .setParameter(5, traceparent())
            .executeUpdate();
    }

    /** El contexto de la traza actual en formato W3C: 00-{traceId}-{spanId}-{flags}. */
    static String traceparent() {
        SpanContext span = Span.current().getSpanContext();
        return span.isValid()
            ? "00-" + span.getTraceId() + "-" + span.getSpanId() + "-" + span.getTraceFlags().asHex()
            : null;
    }
}
