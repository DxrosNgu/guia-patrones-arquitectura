package com.mercadoinventos.orders;

import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.failure.ApplicationFailure;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * La misma API que el orquestador hecho a mano. Debajo, cada pedido es una ejecución del workflow
 * {@link OrderSaga} con el id del pedido: crearlo la inicia, verlo es una query y cancelarlo es un update.
 * No hay base de datos: el estado de cada saga lo guarda Temporal.
 */
@Path("/api/orders")
public class OrderResource {

    public record ItemRequest(@NotBlank String sku, @Positive int quantity, @NotNull @Positive BigDecimal unitPrice) {
    }

    public record OrderRequest(@NotBlank String customerId, @NotEmpty List<@Valid ItemRequest> items) {
    }

    private final WorkflowClient temporal;
    private final String taskQueue;
    private final Duration stepTimeout;
    private final int maxAttempts;

    OrderResource(WorkflowClient temporal,
                  @ConfigProperty(name = "quarkus.temporal.worker.task-queue") String taskQueue,
                  @ConfigProperty(name = "saga.step-timeout") Duration stepTimeout,
                  @ConfigProperty(name = "saga.max-attempts") int maxAttempts) {
        this.temporal = temporal;
        this.taskQueue = taskQueue;
        this.stepTimeout = stepTimeout;
        this.maxAttempts = maxAttempts;
    }

    @POST
    public Response place(@Valid OrderRequest request) {
        SagaOrder order = SagaOrder.create(UUID.randomUUID().toString(), request.customerId(),
            request.items().stream().map(i -> new SagaOrder.Item(i.sku(), i.quantity(), i.unitPrice())).toList(),
            Instant.now(), stepTimeout, maxAttempts);
        OrderSaga saga = temporal.newWorkflowStub(OrderSaga.class,
            WorkflowOptions.newBuilder().setWorkflowId(order.id()).setTaskQueue(taskQueue).build());
        // start() solo pide a Temporal que la inicie: responde enseguida, y la saga corre en un worker.
        WorkflowClient.start(saga::run, order);
        SagaView started = new SagaView(order.id(), order.customerId(), "PENDING", SagaView.State.RESERVING_STOCK,
            1, null, order.total(), order.currency(), order.items(), order.createdAt(), order.createdAt(), null);
        return Response.accepted(started).build();
    }

    /** Las últimas 50 sagas. La lista la da la "visibilidad" de Temporal; el estado, una query a cada una. */
    @GET
    public List<SagaView> list() {
        return temporal.listExecutions("WorkflowType = 'OrderSaga'")
            .limit(50)
            .map(execution -> viewOrNull(execution.getExecution().getWorkflowId()))
            .filter(Objects::nonNull)
            .map(SagaView::withoutTimeline)
            .sorted(Comparator.comparing(SagaView::createdAt).reversed())
            .toList();
    }

    @GET
    @Path("/{id}")
    public SagaView get(@PathParam("id") String id) {
        SagaView view = viewOrNull(id);
        if (view == null) {
            throw new NotFoundException();
        }
        return view;
    }

    @POST
    @Path("/{id}/cancel")
    public SagaView cancel(@PathParam("id") String id) {
        try {
            return temporal.newWorkflowStub(OrderSaga.class, id).cancel();
        } catch (WorkflowUpdateException e) {
            // El validador lo rechazó: ya se pasó el pivote.
            String reason = e.getCause() instanceof ApplicationFailure failure ? failure.getOriginalMessage() : e.getMessage();
            throw conflict(reason);
        } catch (WorkflowNotFoundException e) {
            // O no existe, o ya terminó (una ejecución cerrada no acepta updates).
            SagaView view = viewOrNull(id);
            if (view == null) {
                throw new NotFoundException();
            }
            throw conflict("No se puede cancelar en " + view.sagaState() + ": la saga terminó");
        }
    }

    private SagaView viewOrNull(String id) {
        try {
            return temporal.newWorkflowStub(OrderSaga.class, id).view();
        } catch (WorkflowNotFoundException e) {
            return null;
        }
    }

    private static WebApplicationException conflict(String detail) {
        return new WebApplicationException(Response.status(Response.Status.CONFLICT)
            .type(MediaType.APPLICATION_JSON).entity(Map.of("detail", detail)).build());
    }
}
