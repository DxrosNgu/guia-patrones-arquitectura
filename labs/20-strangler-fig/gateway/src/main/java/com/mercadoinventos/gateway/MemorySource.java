package com.mercadoinventos.gateway;

import java.util.function.Consumer;

/** En memoria: el estado vive solo en ESTE proceso. Con dos réplicas, cada una tiene el suyo. */
class MemorySource implements MigrationSource {

    @Override
    public String name() {
        return "memory";
    }

    @Override
    public Migration load() {
        return Migration.ofStage(1);
    }

    @Override
    public void save(Migration migration) {
        // Nada que guardar afuera: MigrationState ya lo tiene.
    }

    @Override
    public void watch(Consumer<Migration> onChange) {
        // Nadie más puede cambiarlo.
    }
}
