package com.bank.pos.telemetry.internal;

import com.bank.pos.telemetry.internal.TelemetryService.TelemetryIngestRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * Synthetic telemetry emitter strictly for local 'dev' profile demonstrations.
 * Never enabled in 'prod' or 'test'.
 */
@Component
@Profile("dev")
public class SyntheticTelemetryGenerator {

    private static final Logger log = LoggerFactory.getLogger(SyntheticTelemetryGenerator.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TelemetryService telemetryService;

    public SyntheticTelemetryGenerator(TelemetryService telemetryService) {
        this.telemetryService = telemetryService;
    }

    @Scheduled(fixedDelay = 15_000L, initialDelay = 10_000L)
    public void emitHeartbeat() {
        try {
            double jitterLat = (RANDOM.nextDouble() - 0.5) * 0.0001;
            double jitterLon = (RANDOM.nextDouble() - 0.5) * 0.0001;
            telemetryService.ingest(new TelemetryIngestRequest(
                    "synth-" + UUID.randomUUID(),
                    "SN-PAX-0001",
                    Instant.now(),
                    BigDecimal.valueOf(6.601838 + jitterLat),
                    BigDecimal.valueOf(3.351486 + jitterLon),
                    new BigDecimal("8.00"),
                    true,
                    true,
                    85));
        } catch (RuntimeException ex) {
            log.debug("Synthetic telemetry tick skipped: {}", ex.getClass().getSimpleName());
        }
    }
}
