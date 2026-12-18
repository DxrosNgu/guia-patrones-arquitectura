package com.mercadoinventos.gateway;

import java.util.function.Consumer;

/**
 * DÓNDE VIVE el estado de la migración. Tres opciones (MIGRATION_SOURCE):
 *
 * <ul>
 *   <li>{@code memory}: en la memoria de este gateway. Simple, pero cada réplica tiene el suyo.</li>
 *   <li>{@code consul} (opción A): en el almacén clave-valor de Consul. Todas las réplicas lo comparten y
 *       se enteran de cada cambio al instante.</li>
 *   <li>{@code file} (opción B): en un archivo de configuración. Se cambia editando el archivo; el gateway
 *       lo relee solo.</li>
 * </ul>
 */
public interface MigrationSource {

    /** Para mostrar en GET /admin/migration. */
    String name();

    /** El estado al arrancar. */
    Migration load();

    /** Guarda un estado nuevo. Una fuente de solo lectura lanza {@link ReadOnlyException}. */
    void save(Migration migration);

    /** Avisa de los cambios hechos por OTRO (otra réplica, alguien que editó el archivo). */
    void watch(Consumer<Migration> onChange);

    class ReadOnlyException extends RuntimeException {
        public ReadOnlyException(String message) {
            super(message);
        }
    }
}
