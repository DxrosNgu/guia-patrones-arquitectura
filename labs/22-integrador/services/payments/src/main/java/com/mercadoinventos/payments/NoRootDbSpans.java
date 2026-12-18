package com.mercadoinventos.payments;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;

/**
 * Qué trazas se guardan (Quarkus usa este bean en vez del sampler por defecto).
 *
 * <p>El relay del outbox y el vigilante de timeouts consultan la base cada segundo. Sin una petición
 * que las cause, cada consulta abriría una traza NUEVA: un par de trazas por segundo de puro ruido que
 * taparían las de verdad en Tempo. La regla: una consulta a la base (span CLIENT) nunca INICIA una
 * traza. Dentro de una petición o de un mensaje se guarda como siempre.
 *
 * <p>Todo lo demás sigue al padre ({@code parentbased_always_on}): si el gateway decidió no guardar
 * una traza (muestreo en prod), aquí tampoco se guarda.
 */
@ApplicationScoped
public class NoRootDbSpans implements Sampler {

    private final Sampler followParent = Sampler.parentBased(Sampler.alwaysOn());

    @Override
    public SamplingResult shouldSample(Context parentContext, String traceId, String name, SpanKind spanKind,
                                       Attributes attributes, List<LinkData> parentLinks) {
        boolean startsATrace = !Span.fromContext(parentContext).getSpanContext().isValid();
        if (startsATrace && spanKind == SpanKind.CLIENT) {
            return SamplingResult.drop();
        }
        return followParent.shouldSample(parentContext, traceId, name, spanKind, attributes, parentLinks);
    }

    @Override
    public String getDescription() {
        return "NoRootDbSpans{" + followParent.getDescription() + "}";
    }
}
