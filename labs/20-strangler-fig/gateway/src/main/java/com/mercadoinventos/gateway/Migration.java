package com.mercadoinventos.gateway;

/**
 * El estado de la migración: a dónde va cada ruta. Inmutable: cambiarlo es reemplazarlo entero, así
 * todas las réplicas del gateway leen siempre una combinación válida (nunca "medio cambio").
 *
 * @param stage 1 a 5 si es una etapa del lab; 0 si se configuró a mano
 */
public record Migration(int stage, Target catalog, int ordersToNewPercent, boolean legacyEnabled) {

    public enum Target { LEGACY, NEW }

    public Migration {
        if (catalog == null) {
            throw new IllegalArgumentException("Falta catalog (LEGACY o NEW)");
        }
        if (ordersToNewPercent < 0 || ordersToNewPercent > 100) {
            throw new IllegalArgumentException("ordersToNewPercent va de 0 a 100");
        }
        if (!legacyEnabled && (catalog == Target.LEGACY || ordersToNewPercent < 100)) {
            throw new IllegalArgumentException("No se puede apagar el legado mientras todavía recibe tráfico");
        }
    }

    /** Las 5 etapas del lab, como atajos. */
    public static Migration ofStage(int stage) {
        return switch (stage) {
            case 1 -> new Migration(1, Target.LEGACY, 0, true);     // proxy transparente
            case 2 -> new Migration(2, Target.NEW, 0, true);        // /api/catalog al servicio nuevo
            case 3 -> new Migration(3, Target.NEW, 10, true);       // canary: 10 % de /api/orders al nuevo
            case 4 -> new Migration(4, Target.NEW, 100, true);      // todo /api/orders al nuevo
            case 5 -> new Migration(5, Target.NEW, 100, false);     // el legado ya no recibe tráfico
            default -> throw new IllegalArgumentException("Las etapas van de 1 a 5");
        };
    }

    /** Un cambio a mano: lo que no se indica queda igual, y ya no es una etapa "de libro". */
    public Migration with(Target newCatalog, Integer newPercent, Boolean newLegacyEnabled) {
        return new Migration(0,
            newCatalog != null ? newCatalog : catalog,
            newPercent != null ? newPercent : ordersToNewPercent,
            newLegacyEnabled != null ? newLegacyEnabled : legacyEnabled);
    }
}
