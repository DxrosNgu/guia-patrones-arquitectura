package com.mercadoinventos.orders;

import io.quarkus.panache.common.Sort;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import java.util.List;

/**
 * El catálogo, público (sin login). Vive DENTRO de pedidos a propósito: es un CRUD de solo lectura que no
 * justifica un servicio, una base ni un despliegue propios. Ver "Dónde NO usar un patrón" en el README.
 */
@Path("/api/catalog")
@PermitAll
public class CatalogResource {

    @GET
    public List<Product> all() {
        return Product.listAll(Sort.by("sku"));
    }
}
