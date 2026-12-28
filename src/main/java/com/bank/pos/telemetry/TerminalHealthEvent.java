package com.bank.pos.telemetry;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record TerminalHealthEvent(
        UUID assignmentId,
        String serialNumber,
        String tid,
        String branchCode,
        String regionCode,
        String connectivityState,
        String geoComplianceState,
        String ptsaHealth,
        BigDecimal distanceMeters,
        Instant eventTime) {
}
