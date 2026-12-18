package com.mercadoinventos.orders;

import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.UpdateMethod;
import io.temporal.workflow.UpdateValidatorMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * La saga "crear pedido" como workflow de Temporal. Hay una ejecución por pedido, y su id es el del pedido.
 *
 * <ul>
 *   <li>{@code run}: el flujo completo, de principio a fin. Devuelve el estado final.</li>
 *   <li>{@code view} (query): el estado actual, para la API. No cambia nada.</li>
 *   <li>{@code cancel} (update): el cliente cancela. El validador lo rechaza después del pivote, y entonces la
 *       API responde 409 sin que la petición quede en la historia.</li>
 *   <li>{@code retrying} y {@code replyIgnored} (señales): avisos para la línea de tiempo de la UI del lab.</li>
 * </ul>
 */
@WorkflowInterface
public interface OrderSaga {

    @WorkflowMethod
    SagaView.State run(SagaOrder order);

    @QueryMethod
    SagaView view();

    @UpdateMethod
    SagaView cancel();

    @UpdateValidatorMethod(updateName = "cancel")
    void validateCancel();

    /** Temporal reintentó una actividad (su respuesta no llegó a tiempo). */
    @SignalMethod
    void retrying(String command, int attempt);

    /** Llegó una respuesta que nadie esperaba: tarde, duplicada o fuera de orden. */
    @SignalMethod
    void replyIgnored(String replyType);
}
