package com.bank.pos.telemetry.internal;

import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.telemetry.internal.TelemetryService.TelemetryIngestRequest;
import com.bank.pos.telemetry.internal.TelemetryService.TelemetryIngestResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.Instant;

@RestController
@RequestMapping("/api/v1/telemetry")
public class TelemetryController {

    private final TelemetryService telemetryService;
    private final TelemetrySseHub sseHub;

    public TelemetryController(TelemetryService telemetryService, TelemetrySseHub sseHub) {
        this.telemetryService = telemetryService;
        this.sseHub = sseHub;
    }

    @PostMapping
    public ResponseEntity<TelemetryIngestResponse> ingest(
            @RequestHeader(value = "X-Terminal-Key", required = false) String terminalKey,
            @Valid @RequestBody TelemetryPayload payload) {
        telemetryService.verifyIngestKey(terminalKey);
        TelemetryIngestResponse res = telemetryService.ingest(new TelemetryIngestRequest(
                payload.eventId(),
                payload.serialNumber(),
                payload.eventTime(),
                payload.lat(),
                payload.lon(),
                payload.gpsAccuracyM(),
                payload.nibssUp(),
                payload.upslUp(),
                payload.batteryPct()));
        return ResponseEntity.ok(res);
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@AuthenticationPrincipal AuthenticatedActor actor) {
        return sseHub.register(actor);
    }

    public record TelemetryPayload(
            @NotBlank @Size(max = 100) String eventId,
            @NotBlank @Size(max = 64) String serialNumber,
            @NotNull Instant eventTime,
            @NotNull BigDecimal lat,
            @NotNull BigDecimal lon,
            BigDecimal gpsAccuracyM,
            @NotNull Boolean nibssUp,
            @NotNull Boolean upslUp,
            @Min(0) @Max(100) Integer batteryPct) {
    }
}
