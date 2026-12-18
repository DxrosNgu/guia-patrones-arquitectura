package com.mercadoinventos.gateway;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * El estado de la migración que ven las rutas. Una copia local (para decidir cada petición sin ir a la red)
 * que se mantiene al día con la fuente: memoria, Consul o archivo (ver {@link MigrationSource}).
 */
@Component
public class MigrationState {

    private static final Logger LOG = LoggerFactory.getLogger(MigrationState.class);

    private final MigrationSource source;
    private final AtomicReference<Migration> current;

    MigrationState(MigrationSource source) {
        this.source = source;
        this.current = new AtomicReference<>(source.load());
        LOG.info("Estado de la migración desde {}: {}", source.name(), current.get());
        source.watch(changed -> {
            if (!changed.equals(current.getAndSet(changed))) {
                LOG.info("La migración cambió (fuente {}): {}", source.name(), changed);
            }
        });
    }

    /** Las 5 etapas del lab, como atajos. */
    public synchronized void applyStage(int stage) {
        replace(Migration.ofStage(stage));
    }

    public synchronized void update(Migration.Target catalog, Integer ordersToNewPercent, Boolean legacyEnabled) {
        replace(current.get().with(catalog, ordersToNewPercent, legacyEnabled));
    }

    private void replace(Migration next) {
        source.save(next);   // primero afuera: si falla, esta réplica no cambia y las demás tampoco
        current.set(next);
    }

    boolean catalogOnNew() {
        return current.get().catalog() == Migration.Target.NEW;
    }

    /** El canary: cada petición se sortea. Con 10, una de cada diez (en promedio) va al servicio nuevo. */
    boolean orderToNew() {
        int percent = current.get().ordersToNewPercent();
        return percent >= 100 || (percent > 0 && ThreadLocalRandom.current().nextInt(100) < percent);
    }

    boolean legacyEnabled() {
        return current.get().legacyEnabled();
    }

    public Map<String, Object> view() {
        Migration m = current.get();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("stage", m.stage() == 0 ? "manual" : m.stage());
        view.put("catalog", m.catalog());
        view.put("ordersToNewPercent", m.ordersToNewPercent());
        view.put("legacyEnabled", m.legacyEnabled());
        view.put("source", source.name());
        return view;
    }
}
