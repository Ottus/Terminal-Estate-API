package com.bank.pos.shared;

import java.util.Optional;
import java.util.UUID;

public final class CorrelationContext {

    public static final ScopedValue<CorrelationInfo> CURRENT = ScopedValue.newInstance();
    public static final String HEADER_NAME = "X-Correlation-ID";

    private CorrelationContext() {
    }

    public static Optional<CorrelationInfo> current() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    public static String correlationIdOrDefault() {
        return CURRENT.isBound() ? CURRENT.get().correlationId() : "no-correlation-id";
    }

    public record CorrelationInfo(String correlationId, UUID actorId) {
        public CorrelationInfo withActorId(UUID newActorId) {
            return new CorrelationInfo(correlationId, newActorId);
        }
    }
}
