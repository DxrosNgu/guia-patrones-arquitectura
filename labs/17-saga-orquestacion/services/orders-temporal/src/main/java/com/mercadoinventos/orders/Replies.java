package com.mercadoinventos.orders;

import io.smallrye.common.annotation.Blocking;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowException;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.reactive.messaging.Incoming;
import org.jboss.logging.Logger;

/** Las respuestas de los participantes (topic {@code saga.replies}). */
@ApplicationScoped
public class Replies {

    private static final Logger LOG = Logger.getLogger(Replies.class);

    private final CommandChannel channel;
    private final WorkflowClient temporal;

    Replies(CommandChannel channel, WorkflowClient temporal) {
        this.channel = channel;
        this.temporal = temporal;
    }

    @Incoming("replies")
    @Blocking
    public void on(String raw) {
        Envelope reply = Envelope.parse(raw);
        if (channel.deliver(reply)) {
            return;
        }
        // Nadie la esperaba: llegó tarde (S6, S11), duplicada (S7) o fuera de orden (S8). Se descarta, y se
        // avisa al workflow solo para que quede en la línea de tiempo.
        LOG.infof("Pedido %s: %s ignorado (nadie lo esperaba)", reply.orderId(), reply.type());
        try {
            temporal.newWorkflowStub(OrderSaga.class, reply.orderId()).replyIgnored(reply.type());
        } catch (WorkflowException e) {
            // La saga ya terminó: una ejecución cerrada no recibe señales. Queda solo en este log.
            LOG.debugf("Pedido %s: no pude anotar %s (%s)", reply.orderId(), reply.type(), e.getMessage());
        }
    }
}
