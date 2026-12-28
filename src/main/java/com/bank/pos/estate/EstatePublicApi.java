package com.bank.pos.estate;

import com.bank.pos.auth.AuthenticatedActor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EstatePublicApi {

    Optional<TerminalAssignmentView> resolveAssignmentAt(String serialNumber, Instant eventTime);

    TelemetryApplyResult applyTelemetryReading(TelemetryReadingCommand command);

    Optional<TerminalAssignmentView> findAssignmentById(UUID assignmentId);

    int refreshStaleConnectivityStates(Instant now);

    PagedResponse<TerminalSummaryDto> listTerminals(
            AuthenticatedActor actor,
            String connectivityState,
            String geoComplianceState,
            String ptsaHealth,
            String ptspCode,
            boolean includeHistorical,
            int page,
            int size);

    record TerminalAssignmentView(
            UUID assignmentId,
            UUID terminalId,
            String serialNumber,
            String oem,
            String model,
            String ptspCode,
            String tid,
            UUID merchantId,
            String merchantCode,
            String merchantName,
            String branchCode,
            String regionCode,
            BigDecimal registeredLat,
            BigDecimal registeredLon,
            Instant validFrom,
            Instant validTo) {
    }

    record TelemetryReadingCommand(
            UUID assignmentId,
            Instant eventTime,
            BigDecimal lat,
            BigDecimal lon,
            BigDecimal distanceMeters,
            BigDecimal gpsAccuracyMeters,
            boolean nibssUp,
            boolean upslUp,
            String actorRef) {
    }

    record TelemetryApplyResult(
            boolean applied,
            boolean outOfOrder,
            String connectivityState,
            String geoComplianceState,
            String ptsaHealth,
            String branchCode,
            String regionCode,
            String serialNumber,
            String tid,
            BigDecimal distanceMeters) {
    }

    record EstateOverviewResponse(
            long totalActiveAssignments,
            long activeCount,
            long offlineCount,
            long dormantCount,
            long ghostCount,
            long geoBreachCount,
            long pendingBreachCount,
            long lowAccuracyCount,
            long nibssDegradedCount,
            long upslDegradedCount,
            long bothDownCount) {
    }

    record TerminalSummaryDto(
            UUID assignmentId,
            String serialNumber,
            String tid,
            String oem,
            String model,
            String ptspCode,
            String merchantCode,
            String merchantName,
            String branchCode,
            String regionCode,
            String connectivityState,
            String geoComplianceState,
            String ptsaHealth,
            boolean nibssUp,
            boolean upslUp,
            BigDecimal lastDistanceMeters,
            BigDecimal lastGpsAccuracyMeters,
            Instant lastEventTime) {
    }

    record AssignmentHistoryDto(
            UUID assignmentId,
            String serialNumber,
            String oem,
            String model,
            String tid,
            Instant validFrom,
            Instant validTo) {
    }

    record TerminalDetailDto(
            UUID assignmentId,
            String serialNumber,
            String tid,
            String oem,
            String model,
            String ptspCode,
            String merchantCode,
            String merchantName,
            String addressLine,
            String branchCode,
            String regionCode,
            BigDecimal registeredLat,
            BigDecimal registeredLon,
            BigDecimal lastLat,
            BigDecimal lastLon,
            BigDecimal lastDistanceMeters,
            BigDecimal lastGpsAccuracyMeters,
            String connectivityState,
            String geoComplianceState,
            String ptsaHealth,
            boolean nibssUp,
            boolean upslUp,
            int consecutiveOutsideCount,
            int consecutiveInsideCount,
            Instant lastEventTime,
            Instant validFrom,
            Instant validTo,
            List<AssignmentHistoryDto> tidHistory) {
        public TerminalDetailDto {
            tidHistory = tidHistory == null ? List.of() : List.copyOf(tidHistory);
        }
    }

    record PagedResponse<T>(List<T> items, int page, int size, long totalItems) {
        public PagedResponse {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    default void requireScopeCheckIgnored(AuthenticatedActor ignored) {
    }
}
