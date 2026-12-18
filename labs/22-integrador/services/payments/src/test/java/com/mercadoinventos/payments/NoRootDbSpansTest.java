package com.mercadoinventos.payments;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import java.util.List;
import org.junit.jupiter.api.Test;

class NoRootDbSpansTest {

    static final String TRACE = "d65f62f7cf57f8a1981e4a666feaa75b";
    final NoRootDbSpans sampler = new NoRootDbSpans();

    SamplingDecision decide(Context parent, SpanKind kind) {
        return sampler.shouldSample(parent, TRACE, "SELECT outbox", kind, Attributes.empty(), List.of()).getDecision();
    }

    static Context parent(TraceFlags flags) {
        return Context.root().with(Span.wrap(
            SpanContext.createFromRemoteParent(TRACE, "a1b2c3d4e5f60718", flags, TraceState.getDefault())));
    }

    @Test
    void aQueryWithoutARequestBehindItStartsNoTrace() {
        assertThat(decide(Context.root(), SpanKind.CLIENT)).isEqualTo(SamplingDecision.DROP);
    }

    @Test
    void aQueryInsideASampledRequestIsRecorded() {
        assertThat(decide(parent(TraceFlags.getSampled()), SpanKind.CLIENT)).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
    }

    @Test
    void theGatewayDecisionIsRespected() {
        assertThat(decide(parent(TraceFlags.getDefault()), SpanKind.CONSUMER)).isEqualTo(SamplingDecision.DROP);
    }

    @Test
    void requestsAndMessagesWithoutAParentStillStartTraces() {
        assertThat(decide(Context.root(), SpanKind.SERVER)).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
        assertThat(decide(Context.root(), SpanKind.CONSUMER)).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
    }
}
