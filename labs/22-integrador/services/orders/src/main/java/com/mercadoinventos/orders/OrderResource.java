package com.mercadoinventos.orders;

import io.quarkus.panache.common.Sort;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Path("/api/orders")
public class OrderResource {

    /** Solo qué y cuánto: el precio lo pone pedidos (catálogo) y el cliente sale del token. */
    public record ItemRequest(@NotBlank String sku, @Positive int quantity) {
    }

    public record OrderRequest(@NotEmpty List<@Valid ItemRequest> items) {
    }

    public record OrderView(UUID id, String customerId, Order.Status status, SagaInstance.State sagaState,
                            int attempts, String pendingCompensations, BigDecimal total, String currency,
                            List<Order.Item> items, Instant createdAt, Instant updatedAt,
                            List<TimelineEntry> timeline) {
        static OrderView of(Order order, boolean withTimeline) {
            SagaInstance saga = SagaInstance.findById(order.id);
            return new OrderView(order.id, order.customerId, order.status, saga.state, saga.attempts,
                saga.pendingCompensations, order.total, order.currency, order.items, order.createdAt,
                order.updatedAt, withTimeline ? TimelineEntry.of(order.id) : null);
        }
    }

    private final OrderSagaOrchestrator saga;
    private final SecurityIdentity identity;

    OrderResource(OrderSagaOrchestrator saga, SecurityIdentity identity) {
        this.saga = saga;
        this.identity = identity;
    }

    /** Quién compra: el "preferred_username" del token. Nunca un campo del cuerpo (cualquiera lo editaría). */
    private String me() {
        return identity.getPrincipal().getName();
    }

    @POST
    @RolesAllowed("buyer")
    public Response place(@Valid OrderRequest request) {
        List<Order.Item> items = request.items().stream().map(i -> {
            Product product = Product.findById(i.sku());
            if (product == null) {
                throw new UnknownProduct(i.sku());
            }
            return new Order.Item(product.sku, product.name, i.quantity(), product.price);
        }).toList();
        Order order = saga.start(me(), items);
        return Response.accepted(OrderView.of(order, false)).build();
    }

    /** Los pedidos de QUIEN pregunta. */
    @GET
    @Authenticated
    public List<OrderView> mine() {
        List<Order> orders = Order.find("customerId", Sort.descending("createdAt"), me()).page(0, 50).list();
        return orders.stream().map(o -> OrderView.of(o, false)).toList();
    }

    @GET
    @Path("/{id}")
    @Authenticated
    public OrderView get(@PathParam("id") UUID id) {
        return OrderView.of(owned(id), true);
    }

    @POST
    @Path("/{id}/cancel")
    @Authenticated
    public OrderView cancel(@PathParam("id") UUID id) {
        owned(id);
        return OrderView.of(saga.cancel(id), true);
    }

    /** Un pedido ajeno responde 404, no 403: ni siquiera se confirma que exista. */
    private Order owned(UUID id) {
        Order order = Order.findById(id);
        if (order == null || !order.customerId.equals(me())) {
            throw new NotFoundException();
        }
        return order;
    }

    public static class UnknownProduct extends RuntimeException {
        UnknownProduct(String sku) {
            super("No existe el producto " + sku);
        }
    }

    @Provider
    public static class UnknownProductMapper implements ExceptionMapper<UnknownProduct> {
        @Override
        public Response toResponse(UnknownProduct e) {
            return Response.status(422).entity(Map.of("detail", e.getMessage())).build();
        }
    }

    @Provider
    public static class NotCancellableMapper implements ExceptionMapper<OrderSagaOrchestrator.NotCancellable> {
        @Override
        public Response toResponse(OrderSagaOrchestrator.NotCancellable e) {
            return Response.status(Response.Status.CONFLICT).entity(Map.of("detail", e.getMessage())).build();
        }
    }
}
