package com.bank.pos.telemetry.internal;

import com.bank.pos.estate.EstatePublicApi;
import com.bank.pos.estate.EstatePublicApi.TelemetryApplyResult;
import com.bank.pos.estate.EstatePublicApi.TelemetryReadingCommand;
import com.bank.pos.estate.EstatePublicApi.TerminalAssignmentView;
import com.bank.pos.shared.DomainExceptions.BadRequestException;
import com.bank.pos.shared.DomainExceptions.ResourceForbiddenException;
import com.bank.pos.shared.GeoDistance;
import com.bank.pos.shared.PiiRedactor;
import com.bank.pos.telemetry.TerminalHealthEvent;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class TelemetryService {

    private static final Logger log = LoggerFactory.getLogger(TelemetryService.class);
    public static final String DEFAULT_DEV_INGEST_KEY = "dev-only-pos-telemetry-ingest-key-change-in-prod";
    private static final Duration MAX_FUTURE_CLOCK_SKEW = Duration.ofMinutes(5);

    private final JdbcTemplate jdbcTemplate;
    private final EstatePublicApi estatePublicApi;
    private final ApplicationEventPublisher eventPublisher;
    private final Environment environment;
    private final String ingestKey;

    public TelemetryService(
            JdbcTemplate jdbcTemplate,
            EstatePublicApi estatePublicApi,
            ApplicationEventPublisher eventPublisher,
            Environment environment,
            @Value("${app.telemetry.ingest-key:" + DEFAULT_DEV_INGEST_KEY + "}") String ingestKey) {
        this.jdbcTemplate = jdbcTemplate;
        this.estatePublicApi = estatePublicApi;
        this.eventPublisher = eventPublisher;
        this.environment = environment;
        this.ingestKey = ingestKey;
    }

    @PostConstruct
    void validateProdIngestKey() {
        if (environment.acceptsProfiles(Profiles.of("prod"))
                && (ingestKey == null || ingestKey.isBlank() || DEFAULT_DEV_INGEST_KEY.equals(ingestKey.trim()))) {
            throw new IllegalStateException("Production profile requires non-default app.telemetry.ingest-key");
        }
    }

    public void verifyIngestKey(String providedKey) {
        if (providedKey == null || providedKey.isBlank()) {
            throw new BadCredentialsException("Missing terminal ingest key");
        }
        boolean ok = MessageDigest.isEqual(
                ingestKey.trim().getBytes(StandardCharsets.UTF_8),
                providedKey.trim().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            throw new BadCredentialsException("Invalid terminal ingest key");
        }
    }

    @Transactional
    public TelemetryIngestResponse ingest(TelemetryIngestRequest req) {
        if (req.lat().compareTo(new BigDecimal("-90")) < 0 || req.lat().compareTo(new BigDecimal("90")) > 0
                || req.lon().compareTo(new BigDecimal("-180")) < 0 || req.lon().compareTo(new BigDecimal("180")) > 0) {
            throw new BadRequestException("Coordinates out of valid range");
        }

        // Resolve hardware -> logical TID assignment strictly at event_time (handles TID swaps cleanly).
        TerminalAssignmentView assignment = estatePublicApi
                .resolveAssignmentAt(req.serialNumber(), req.eventTime())
                .orElseThrow(() -> new ResourceForbiddenException("Unknown or inactive terminal assignment"));

        Instant receivedAt = Instant.now();
        boolean clockSkew = req.eventTime().isAfter(receivedAt.plus(MAX_FUTURE_CLOCK_SKEW));
        BigDecimal distanceM = GeoDistance.metersBetween(
                assignment.registeredLat(), assignment.registeredLon(), req.lat(), req.lon());

        int inserted = jdbcTemplate.update("""
                INSERT INTO telemetry.telemetry_events (
                    id, event_id, serial_number, tid, event_time, received_at,
                    lat, lon, gps_accuracy_m, distance_m, nibss_up, upsl_up, battery_pct, clock_skew_flg
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (serial_number, event_id, event_time) DO NOTHING
                """,
                UUID.randomUUID(),
                req.eventId().trim(),
                assignment.serialNumber(),
                assignment.tid(),
                Timestamp.from(req.eventTime()),
                Timestamp.from(receivedAt),
                req.lat(),
                req.lon(),
                req.gpsAccuracyM(),
                distanceM,
                req.nibssUp(),
                req.upslUp(),
                req.batteryPct(),
                clockSkew);

        if (inserted == 0) {
            return new TelemetryIngestResponse(
                    req.eventId().trim(), true, false, clockSkew, distanceM, null, null, null);
        }

        if (clockSkew) {
            log.warn("Quarantined clock-skewed telemetry serial={} eventId={}",
                    PiiRedactor.sanitizeLog(assignment.serialNumber()),
                    PiiRedactor.sanitizeLog(req.eventId()));
            return new TelemetryIngestResponse(
                    req.eventId().trim(), false, false, true, distanceM, null, null, null);
        }

        TelemetryApplyResult applied = estatePublicApi.applyTelemetryReading(new TelemetryReadingCommand(
                assignment.assignmentId(),
                req.eventTime(),
                req.lat(),
                req.lon(),
                distanceM,
                req.gpsAccuracyM(),
                req.nibssUp(),
                req.upslUp(),
                "TELEMETRY:" + assignment.serialNumber()));

        if (applied.applied()) {
            eventPublisher.publishEvent(new TerminalHealthEvent(
                    assignment.assignmentId(),
                    applied.serialNumber(),
                    applied.tid(),
                    applied.branchCode(),
                    applied.regionCode(),
                    applied.connectivityState(),
                    applied.geoComplianceState(),
                    applied.ptsaHealth(),
                    distanceM,
                    req.eventTime()));
        }

        return new TelemetryIngestResponse(
                req.eventId().trim(),
                false,
                applied.outOfOrder(),
                false,
                distanceM,
                applied.connectivityState(),
                applied.geoComplianceState(),
                applied.ptsaHealth());
    }

    public record TelemetryIngestRequest(
            String eventId,
            String serialNumber,
            Instant eventTime,
            BigDecimal lat,
            BigDecimal lon,
            BigDecimal gpsAccuracyM,
            boolean nibssUp,
            boolean upslUp,
            Integer batteryPct) {
    }

    public record TelemetryIngestResponse(
            String eventId,
            boolean deduplicated,
            boolean outOfOrder,
            boolean clockSkewFlagged,
            BigDecimal distanceMeters,
            String connectivityState,
            String geoComplianceState,
            String ptsaHealth) {
    }
}
