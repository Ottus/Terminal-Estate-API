package com.bank.pos.estate.internal;

import com.bank.pos.audit.AuditPublicApi;
import com.bank.pos.auth.AuthPublicApi;
import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.auth.Role;
import com.bank.pos.estate.EstatePublicApi;
import com.bank.pos.shared.DomainExceptions.BadRequestException;
import com.bank.pos.shared.DomainExceptions.ConflictException;
import com.bank.pos.shared.DomainExceptions.ResourceForbiddenException;
import com.bank.pos.shared.GeoDistance;
import com.bank.pos.shared.PiiRedactor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class EstateService implements EstatePublicApi {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Duration OFFLINE_AFTER = Duration.ofMinutes(60);
    private static final Duration DORMANT_AFTER = Duration.ofDays(7);
    private static final Duration GHOST_AFTER = Duration.ofDays(30);

    private final JdbcTemplate jdbcTemplate;
    private final AuthPublicApi authPublicApi;
    private final AuditPublicApi auditPublicApi;

    public EstateService(
            JdbcTemplate jdbcTemplate,
            AuthPublicApi authPublicApi,
            AuditPublicApi auditPublicApi) {
        this.jdbcTemplate = jdbcTemplate;
        this.authPublicApi = authPublicApi;
        this.auditPublicApi = auditPublicApi;
    }

    @Transactional(readOnly = true)
    public EstateOverviewResponse getOverview(AuthenticatedActor actor) {
        String branchFilter = actor.role() == Role.BRANCH_OPS ? actor.branchCode() : null;
        String regionFilter = actor.role() == Role.REGIONAL_OPS ? actor.regionCode() : null;

        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) AS total_active_assignments,
                       COUNT(*) FILTER (WHERE s.connectivity_state = 'ACTIVE') AS active_cnt,
                       COUNT(*) FILTER (WHERE s.connectivity_state = 'OFFLINE') AS offline_cnt,
                       COUNT(*) FILTER (WHERE s.connectivity_state = 'DORMANT') AS dormant_cnt,
                       COUNT(*) FILTER (WHERE s.connectivity_state = 'GHOST') AS ghost_cnt,
                       COUNT(*) FILTER (WHERE s.geo_compliance_state = 'GEO_BREACH') AS geo_breach_cnt,
                       COUNT(*) FILTER (WHERE s.geo_compliance_state = 'PENDING_BREACH') AS pending_breach_cnt,
                       COUNT(*) FILTER (WHERE s.geo_compliance_state = 'LOW_ACCURACY') AS low_acc_cnt,
                       COUNT(*) FILTER (WHERE s.ptsa_health = 'NIBSS_DEGRADED') AS nibss_deg_cnt,
                       COUNT(*) FILTER (WHERE s.ptsa_health = 'UPSL_DEGRADED') AS upsl_deg_cnt,
                       COUNT(*) FILTER (WHERE s.ptsa_health = 'BOTH_DOWN') AS both_down_cnt
                  FROM estate.terminal_assignments a
                  JOIN estate.merchants m ON m.id = a.merchant_id
                  JOIN estate.terminal_state s ON s.terminal_assignment_id = a.id
                 WHERE a.valid_to IS NULL
                   AND (CAST(? AS VARCHAR) IS NULL OR m.branch_code = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR m.region_code = ?)
                """, (rs, rowNum) -> new EstateOverviewResponse(
                rs.getLong("total_active_assignments"),
                rs.getLong("active_cnt"),
                rs.getLong("offline_cnt"),
                rs.getLong("dormant_cnt"),
                rs.getLong("ghost_cnt"),
                rs.getLong("geo_breach_cnt"),
                rs.getLong("pending_breach_cnt"),
                rs.getLong("low_acc_cnt"),
                rs.getLong("nibss_deg_cnt"),
                rs.getLong("upsl_deg_cnt"),
                rs.getLong("both_down_cnt")), branchFilter, branchFilter, regionFilter, regionFilter);
    }

    @Override
    @Transactional(readOnly = true)
    public PagedResponse<TerminalSummaryDto> listTerminals(
            AuthenticatedActor actor,
            String connectivityState,
            String geoComplianceState,
            String ptsaHealth,
            String ptspCode,
            boolean includeHistorical,
            int page,
            int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.clamp(size, 1, MAX_PAGE_SIZE);
        String branchFilter = actor.role() == Role.BRANCH_OPS ? actor.branchCode() : null;
        String regionFilter = actor.role() == Role.REGIONAL_OPS ? actor.regionCode() : null;
        String connFilter = blankToNull(connectivityState);
        String geoFilter = blankToNull(geoComplianceState);
        String ptsaFilter = blankToNull(ptsaHealth);
        String ptspFilter = blankToNull(ptspCode);

        Long total = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                  FROM estate.terminal_assignments a
                  JOIN estate.terminals t ON t.id = a.terminal_id
                  JOIN estate.merchants m ON m.id = a.merchant_id
                  JOIN estate.terminal_state s ON s.terminal_assignment_id = a.id
                 WHERE (? = TRUE OR a.valid_to IS NULL)
                   AND (CAST(? AS VARCHAR) IS NULL OR m.branch_code = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR m.region_code = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR s.connectivity_state = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR s.geo_compliance_state = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR s.ptsa_health = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR t.ptsp_code = ?)
                """, Long.class,
                includeHistorical,
                branchFilter, branchFilter,
                regionFilter, regionFilter,
                connFilter, connFilter,
                geoFilter, geoFilter,
                ptsaFilter, ptsaFilter,
                ptspFilter, ptspFilter);
        long totalItems = total != null ? total : 0L;

        List<TerminalSummaryDto> items = jdbcTemplate.query("""
                SELECT a.id AS assignment_id, t.serial_number, a.tid, t.oem, t.model, t.ptsp_code,
                       m.merchant_code, m.merchant_name, m.branch_code, m.region_code,
                       s.connectivity_state, s.geo_compliance_state, s.ptsa_health,
                       s.nibss_up, s.upsl_up, s.last_distance_m, s.last_gps_accuracy_m, s.last_event_time
                  FROM estate.terminal_assignments a
                  JOIN estate.terminals t ON t.id = a.terminal_id
                  JOIN estate.merchants m ON m.id = a.merchant_id
                  JOIN estate.terminal_state s ON s.terminal_assignment_id = a.id
                 WHERE (? = TRUE OR a.valid_to IS NULL)
                   AND (CAST(? AS VARCHAR) IS NULL OR m.branch_code = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR m.region_code = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR s.connectivity_state = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR s.geo_compliance_state = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR s.ptsa_health = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR t.ptsp_code = ?)
                 ORDER BY a.tid ASC, a.valid_from DESC
                 LIMIT ? OFFSET ?
                """, this::mapSummary,
                includeHistorical,
                branchFilter, branchFilter,
                regionFilter, regionFilter,
                connFilter, connFilter,
                geoFilter, geoFilter,
                ptsaFilter, ptsaFilter,
                ptspFilter, ptspFilter,
                safeSize, (long) safePage * safeSize);
        return new PagedResponse<>(items, safePage, safeSize, totalItems);
    }

    @Transactional(readOnly = true)
    public TerminalDetailDto getTerminalDetail(AuthenticatedActor actor, UUID assignmentId) {
        if (assignmentId == null) {
            throw new ResourceForbiddenException("Access denied");
        }
        List<DetailRow> rows = jdbcTemplate.query("""
                SELECT a.id AS assignment_id, t.serial_number, a.tid, t.oem, t.model, t.ptsp_code,
                       m.merchant_code, m.merchant_name, m.address_line, m.branch_code, m.region_code,
                       m.registered_lat, m.registered_lon,
                       s.last_lat, s.last_lon, s.last_distance_m, s.last_gps_accuracy_m,
                       s.connectivity_state, s.geo_compliance_state, s.ptsa_health,
                       s.nibss_up, s.upsl_up, s.consecutive_outside_count, s.consecutive_inside_count,
                       s.last_event_time, a.valid_from, a.valid_to
                  FROM estate.terminal_assignments a
                  JOIN estate.terminals t ON t.id = a.terminal_id
                  JOIN estate.merchants m ON m.id = a.merchant_id
                  JOIN estate.terminal_state s ON s.terminal_assignment_id = a.id
                 WHERE a.id = ?
                """, this::mapDetailRow, assignmentId);

        if (rows.isEmpty()) {
            // Anti-enumeration: identical 403 for non-existent and cross-branch IDs.
            throw new ResourceForbiddenException("Access denied");
        }
        DetailRow row = rows.getFirst();
        authPublicApi.requireBranchAccess(actor, row.branchCode(), row.regionCode());

        List<AssignmentHistoryDto> history = jdbcTemplate.query("""
                SELECT a.id AS assignment_id, t.serial_number, t.oem, t.model, a.tid, a.valid_from, a.valid_to
                  FROM estate.terminal_assignments a
                  JOIN estate.terminals t ON t.id = a.terminal_id
                 WHERE a.tid = ?
                 ORDER BY a.valid_from DESC
                """,
                (rs, rowNum) -> new AssignmentHistoryDto(
                        rs.getObject("assignment_id", UUID.class),
                        rs.getString("serial_number"),
                        rs.getString("oem"),
                        rs.getString("model"),
                        rs.getString("tid").trim(),
                        toInstant(rs.getObject("valid_from", OffsetDateTime.class)),
                        toInstant(rs.getObject("valid_to", OffsetDateTime.class))),
                row.tid());

        return new TerminalDetailDto(
                row.assignmentId(), row.serialNumber(), row.tid(), row.oem(), row.model(), row.ptspCode(),
                row.merchantCode(), row.merchantName(), row.addressLine(), row.branchCode(), row.regionCode(),
                row.registeredLat(), row.registeredLon(), row.lastLat(), row.lastLon(),
                row.lastDistanceM(), row.lastGpsAccuracyM(), row.connectivityState(),
                row.geoComplianceState(), row.ptsaHealth(), row.nibssUp(), row.upslUp(),
                row.consecutiveOutside(), row.consecutiveInside(), row.lastEventTime(),
                row.validFrom(), row.validTo(), history);
    }

    @Transactional
    public TerminalDetailDto swapTerminal(AuthenticatedActor actor, SwapTerminalRequest request) {
        if (actor.role() != Role.ADMIN) {
            throw new ResourceForbiddenException("Access denied");
        }
        Instant swapTime = request.swapTime() != null ? request.swapTime() : Instant.now();

        List<OldAssignment> existing = jdbcTemplate.query("""
                SELECT a.id, a.tid, a.merchant_id, a.valid_from, a.valid_to, t.ptsp_code, m.branch_code
                  FROM estate.terminal_assignments a
                  JOIN estate.terminals t ON t.id = a.terminal_id
                  JOIN estate.merchants m ON m.id = a.merchant_id
                 WHERE a.id = ?
                   FOR UPDATE
                """,
                (rs, rowNum) -> new OldAssignment(
                        rs.getObject("id", UUID.class),
                        rs.getString("tid").trim(),
                        rs.getObject("merchant_id", UUID.class),
                        toInstant(rs.getObject("valid_from", OffsetDateTime.class)),
                        toInstant(rs.getObject("valid_to", OffsetDateTime.class)),
                        rs.getString("ptsp_code"),
                        rs.getString("branch_code")),
                request.currentAssignmentId());

        if (existing.isEmpty()) {
            throw new ResourceForbiddenException("Access denied");
        }
        OldAssignment old = existing.getFirst();
        if (old.validTo() != null) {
            throw new ConflictException("Assignment is already closed");
        }
        if (!swapTime.isAfter(old.validFrom())) {
            throw new BadRequestException("swapTime must be after current assignment validFrom");
        }

        jdbcTemplate.update("""
                UPDATE estate.terminal_assignments SET valid_to = ? WHERE id = ?
                """, Timestamp.from(swapTime), old.id());
        jdbcTemplate.update("""
                UPDATE estate.terminal_state
                   SET connectivity_state = 'DECOMMISSIONED', updated_at = now(), version = version + 1
                 WHERE terminal_assignment_id = ?
                """, old.id());

        UUID newTerminalId = UUID.randomUUID();
        String newSerial = request.newSerialNumber().trim();
        try {
            jdbcTemplate.update("""
                    INSERT INTO estate.terminals (id, serial_number, oem, model, ptsp_code)
                    VALUES (?, ?, ?, ?, ?)
                    """, newTerminalId, newSerial, request.oem().trim(), request.model().trim(),
                    request.ptspCode() != null && !request.ptspCode().isBlank() ? request.ptspCode().trim() : old.ptspCode());
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException("Serial number already exists or overlaps");
        }

        UUID newAssignmentId = UUID.randomUUID();
        try {
            jdbcTemplate.update("""
                    INSERT INTO estate.terminal_assignments (id, terminal_id, tid, merchant_id, valid_from, valid_to)
                    VALUES (?, ?, ?, ?, ?, NULL)
                    """, newAssignmentId, newTerminalId, old.tid(), old.merchantId(), Timestamp.from(swapTime));
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException("Overlapping assignment window for TID " + old.tid());
        }

        jdbcTemplate.update("""
                INSERT INTO estate.terminal_state (
                    terminal_assignment_id, connectivity_state, geo_compliance_state, ptsa_health,
                    nibss_up, upsl_up, consecutive_outside_count, consecutive_inside_count
                ) VALUES (?, 'PROVISIONED', 'COMPLIANT', 'DUAL_UP', TRUE, TRUE, 0, 0)
                """, newAssignmentId);

        auditPublicApi.appendAuditEvent(
                "ESTATE",
                actor.userId().toString(),
                "TERMINAL_SWAPPED",
                "{\"oldAssignmentId\":\"" + old.id() + "\",\"newAssignmentId\":\"" + newAssignmentId
                        + "\",\"tid\":\"" + PiiRedactor.sanitizeLog(old.tid())
                        + "\",\"newSerial\":\"" + PiiRedactor.sanitizeLog(newSerial) + "\"}");

        return getTerminalDetail(actor, newAssignmentId);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<TerminalAssignmentView> resolveAssignmentAt(String serialNumber, Instant eventTime) {
        if (serialNumber == null || serialNumber.isBlank() || eventTime == null) {
            return Optional.empty();
        }
        List<TerminalAssignmentView> rows = jdbcTemplate.query("""
                SELECT a.id AS assignment_id, t.id AS terminal_id, t.serial_number, t.oem, t.model, t.ptsp_code,
                       a.tid, m.id AS merchant_id, m.merchant_code, m.merchant_name, m.branch_code, m.region_code,
                       m.registered_lat, m.registered_lon, a.valid_from, a.valid_to
                  FROM estate.terminal_assignments a
                  JOIN estate.terminals t ON t.id = a.terminal_id
                  JOIN estate.merchants m ON m.id = a.merchant_id
                 WHERE t.serial_number = ?
                   AND a.valid_from <= ?
                   AND (a.valid_to IS NULL OR ? < a.valid_to)
                """, this::mapAssignmentView, serialNumber.trim(), Timestamp.from(eventTime), Timestamp.from(eventTime));
        return rows.stream().findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, List<TerminalAssignmentView>> findAssignmentsForSerialsInWindow(
            Collection<String> serialNumbers, Instant minEventTime, Instant maxEventTime) {
        if (serialNumbers == null || serialNumbers.isEmpty() || minEventTime == null || maxEventTime == null) {
            return Map.of();
        }
        Set<String> distinct = new LinkedHashSet<>();
        for (String serial : serialNumbers) {
            if (serial != null && !serial.isBlank()) {
                distinct.add(serial.trim());
            }
        }
        if (distinct.isEmpty()) {
            return Map.of();
        }
        String[] serialArray = distinct.toArray(String[]::new);
        Timestamp maxTs = Timestamp.from(maxEventTime);
        Timestamp minTs = Timestamp.from(minEventTime);

        return jdbcTemplate.execute((java.sql.Connection conn) -> {
            Array pgArray = conn.createArrayOf("text", serialArray);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT a.id AS assignment_id, t.id AS terminal_id, t.serial_number, t.oem, t.model, t.ptsp_code,
                           a.tid, m.id AS merchant_id, m.merchant_code, m.merchant_name, m.branch_code, m.region_code,
                           m.registered_lat, m.registered_lon, a.valid_from, a.valid_to
                      FROM estate.terminal_assignments a
                      JOIN estate.terminals t ON t.id = a.terminal_id
                      JOIN estate.merchants m ON m.id = a.merchant_id
                     WHERE t.serial_number = ANY(?)
                       AND a.valid_from <= ?
                       AND (a.valid_to IS NULL OR a.valid_to > ?)
                     ORDER BY t.serial_number ASC, a.valid_from ASC
                    """)) {
                ps.setArray(1, pgArray);
                ps.setTimestamp(2, maxTs);
                ps.setTimestamp(3, minTs);
                Map<String, List<TerminalAssignmentView>> grouped = new LinkedHashMap<>();
                try (ResultSet rs = ps.executeQuery()) {
                    int rowNum = 0;
                    while (rs.next()) {
                        TerminalAssignmentView view = mapAssignmentView(rs, rowNum++);
                        grouped.computeIfAbsent(view.serialNumber(), ignored -> new ArrayList<>()).add(view);
                    }
                }
                Map<String, List<TerminalAssignmentView>> immutable = new LinkedHashMap<>(grouped.size());
                for (Map.Entry<String, List<TerminalAssignmentView>> entry : grouped.entrySet()) {
                    immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
                }
                return Map.copyOf(immutable);
            } finally {
                pgArray.free();
            }
        });
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<TerminalAssignmentView> findAssignmentById(UUID assignmentId) {
        if (assignmentId == null) {
            return Optional.empty();
        }
        List<TerminalAssignmentView> rows = jdbcTemplate.query("""
                SELECT a.id AS assignment_id, t.id AS terminal_id, t.serial_number, t.oem, t.model, t.ptsp_code,
                       a.tid, m.id AS merchant_id, m.merchant_code, m.merchant_name, m.branch_code, m.region_code,
                       m.registered_lat, m.registered_lon, a.valid_from, a.valid_to
                  FROM estate.terminal_assignments a
                  JOIN estate.terminals t ON t.id = a.terminal_id
                  JOIN estate.merchants m ON m.id = a.merchant_id
                 WHERE a.id = ?
                """, this::mapAssignmentView, assignmentId);
        return rows.stream().findFirst();
    }

    @Override
    @Transactional
    public TelemetryApplyResult applyTelemetryReading(TelemetryReadingCommand cmd) {
        List<StateRow> rows = jdbcTemplate.query("""
                SELECT s.connectivity_state, s.geo_compliance_state, s.ptsa_health,
                       s.last_event_time, s.consecutive_outside_count, s.consecutive_inside_count,
                       t.serial_number, a.tid, m.branch_code, m.region_code, a.valid_to
                  FROM estate.terminal_state s
                  JOIN estate.terminal_assignments a ON a.id = s.terminal_assignment_id
                  JOIN estate.terminals t ON t.id = a.terminal_id
                  JOIN estate.merchants m ON m.id = a.merchant_id
                 WHERE s.terminal_assignment_id = ?
                   FOR UPDATE OF s
                """,
                (rs, rowNum) -> new StateRow(
                        rs.getString("connectivity_state"),
                        rs.getString("geo_compliance_state"),
                        rs.getString("ptsa_health"),
                        toInstant(rs.getObject("last_event_time", OffsetDateTime.class)),
                        rs.getInt("consecutive_outside_count"),
                        rs.getInt("consecutive_inside_count"),
                        rs.getString("serial_number"),
                        rs.getString("tid").trim(),
                        rs.getString("branch_code"),
                        rs.getString("region_code"),
                        toInstant(rs.getObject("valid_to", OffsetDateTime.class))),
                cmd.assignmentId());

        if (rows.isEmpty()) {
            throw new ResourceForbiddenException("Access denied");
        }
        StateRow current = rows.getFirst();

        // Out-of-order guard: older event_time never overwrites fresher live state.
        if (current.lastEventTime() != null && cmd.eventTime().isBefore(current.lastEventTime())) {
            return new TelemetryApplyResult(
                    false, true, current.connectivityState(), current.geoComplianceState(),
                    current.ptsaHealth(), current.branchCode(), current.regionCode(),
                    current.serialNumber(), current.tid(), cmd.distanceMeters());
        }

        String nextGeo = current.geoComplianceState();
        int outside = current.outsideCount();
        int inside = current.insideCount();

        boolean lowAccuracy = cmd.gpsAccuracyMeters() != null
                && cmd.gpsAccuracyMeters().compareTo(GeoDistance.MAX_ACCEPTABLE_ACCURACY_METERS) > 0;

        if (lowAccuracy) {
            if (!"GEO_BREACH".equals(current.geoComplianceState())) {
                nextGeo = "LOW_ACCURACY";
            }
        } else if (cmd.distanceMeters().compareTo(GeoDistance.INSTANT_BREACH_METERS) > 0) {
            outside = outside + 1;
            inside = 0;
            nextGeo = "GEO_BREACH";
        } else if (cmd.distanceMeters().compareTo(GeoDistance.CBN_GEOFENCE_LIMIT_METERS) > 0) {
            outside = outside + 1;
            inside = 0;
            nextGeo = (outside >= 2 || "GEO_BREACH".equals(current.geoComplianceState()))
                    ? "GEO_BREACH"
                    : "PENDING_BREACH";
        } else if (cmd.distanceMeters().compareTo(GeoDistance.HYSTERESIS_CLEAR_METERS) <= 0) {
            inside = inside + 1;
            outside = 0;
            if (inside >= 2) {
                nextGeo = "COMPLIANT";
            }
        }
        // Between 55.00m and 70.00m: hold current state to eliminate edge flapping.

        String nextPtsa;
        if (cmd.nibssUp() && cmd.upslUp()) {
            nextPtsa = "DUAL_UP";
        } else if (!cmd.nibssUp() && !cmd.upslUp()) {
            nextPtsa = "BOTH_DOWN";
        } else if (!cmd.nibssUp()) {
            nextPtsa = "NIBSS_DEGRADED";
        } else {
            nextPtsa = "UPSL_DEGRADED";
        }

        String nextConn = current.validTo() == null ? "ACTIVE" : current.connectivityState();

        jdbcTemplate.update("""
                UPDATE estate.terminal_state
                   SET connectivity_state = ?,
                       geo_compliance_state = ?,
                       ptsa_health = ?,
                       nibss_up = ?,
                       upsl_up = ?,
                       last_event_time = ?,
                       last_lat = ?,
                       last_lon = ?,
                       last_distance_m = ?,
                       last_gps_accuracy_m = ?,
                       consecutive_outside_count = ?,
                       consecutive_inside_count = ?,
                       updated_at = now(),
                       version = version + 1
                 WHERE terminal_assignment_id = ?
                """,
                nextConn, nextGeo, nextPtsa, cmd.nibssUp(), cmd.upslUp(),
                Timestamp.from(cmd.eventTime()), cmd.lat(), cmd.lon(),
                cmd.distanceMeters(), cmd.gpsAccuracyMeters(),
                outside, inside, cmd.assignmentId());

        if (!nextGeo.equals(current.geoComplianceState()) && "GEO_BREACH".equals(nextGeo)) {
            auditPublicApi.appendAuditEvent(
                    "GEO",
                    cmd.actorRef(),
                    "GEO_BREACH_OPENED",
                    "{\"assignmentId\":\"" + cmd.assignmentId() + "\",\"distanceM\":" + cmd.distanceMeters() + "}");
        }
        if (!nextPtsa.equals(current.ptsaHealth()) && !"DUAL_UP".equals(nextPtsa)) {
            auditPublicApi.appendAuditEvent(
                    "PTSA",
                    cmd.actorRef(),
                    "PTSA_HEALTH_DEGRADED",
                    "{\"assignmentId\":\"" + cmd.assignmentId() + "\",\"ptsaHealth\":\"" + nextPtsa + "\"}");
        }

        return new TelemetryApplyResult(
                true, false, nextConn, nextGeo, nextPtsa,
                current.branchCode(), current.regionCode(),
                current.serialNumber(), current.tid(), cmd.distanceMeters());
    }

    @Override
    @Transactional
    public int refreshStaleConnectivityStates(Instant now) {
        int offline = jdbcTemplate.update("""
                UPDATE estate.terminal_state
                   SET connectivity_state = 'OFFLINE', updated_at = now(), version = version + 1
                 WHERE connectivity_state = 'ACTIVE'
                   AND last_event_time < ?
                """, Timestamp.from(now.minus(OFFLINE_AFTER)));
        int dormant = jdbcTemplate.update("""
                UPDATE estate.terminal_state
                   SET connectivity_state = 'DORMANT', updated_at = now(), version = version + 1
                 WHERE connectivity_state IN ('ACTIVE', 'OFFLINE')
                   AND last_event_time < ?
                """, Timestamp.from(now.minus(DORMANT_AFTER)));
        int ghost = jdbcTemplate.update("""
                UPDATE estate.terminal_state
                   SET connectivity_state = 'GHOST', updated_at = now(), version = version + 1
                 WHERE connectivity_state IN ('ACTIVE', 'OFFLINE', 'DORMANT')
                   AND last_event_time < ?
                """, Timestamp.from(now.minus(GHOST_AFTER)));
        return offline + dormant + ghost;
    }

    private static String blankToNull(String rawValue) {
        return (rawValue == null || rawValue.isBlank()) ? null : rawValue.trim();
    }

    private TerminalAssignmentView mapAssignmentView(ResultSet rs, int rowNum) throws SQLException {
        return new TerminalAssignmentView(
                rs.getObject("assignment_id", UUID.class),
                rs.getObject("terminal_id", UUID.class),
                rs.getString("serial_number"),
                rs.getString("oem"),
                rs.getString("model"),
                rs.getString("ptsp_code"),
                rs.getString("tid").trim(),
                rs.getObject("merchant_id", UUID.class),
                rs.getString("merchant_code"),
                rs.getString("merchant_name"),
                rs.getString("branch_code"),
                rs.getString("region_code"),
                rs.getBigDecimal("registered_lat"),
                rs.getBigDecimal("registered_lon"),
                toInstant(rs.getObject("valid_from", OffsetDateTime.class)),
                toInstant(rs.getObject("valid_to", OffsetDateTime.class)));
    }

    private TerminalSummaryDto mapSummary(ResultSet rs, int rowNum) throws SQLException {
        return new TerminalSummaryDto(
                rs.getObject("assignment_id", UUID.class),
                rs.getString("serial_number"),
                rs.getString("tid").trim(),
                rs.getString("oem"),
                rs.getString("model"),
                rs.getString("ptsp_code"),
                rs.getString("merchant_code"),
                rs.getString("merchant_name"),
                rs.getString("branch_code"),
                rs.getString("region_code"),
                rs.getString("connectivity_state"),
                rs.getString("geo_compliance_state"),
                rs.getString("ptsa_health"),
                rs.getBoolean("nibss_up"),
                rs.getBoolean("upsl_up"),
                rs.getBigDecimal("last_distance_m"),
                rs.getBigDecimal("last_gps_accuracy_m"),
                toInstant(rs.getObject("last_event_time", OffsetDateTime.class)));
    }

    private DetailRow mapDetailRow(ResultSet rs, int rowNum) throws SQLException {
        return new DetailRow(
                rs.getObject("assignment_id", UUID.class),
                rs.getString("serial_number"),
                rs.getString("tid").trim(),
                rs.getString("oem"),
                rs.getString("model"),
                rs.getString("ptsp_code"),
                rs.getString("merchant_code"),
                rs.getString("merchant_name"),
                rs.getString("address_line"),
                rs.getString("branch_code"),
                rs.getString("region_code"),
                rs.getBigDecimal("registered_lat"),
                rs.getBigDecimal("registered_lon"),
                rs.getBigDecimal("last_lat"),
                rs.getBigDecimal("last_lon"),
                rs.getBigDecimal("last_distance_m"),
                rs.getBigDecimal("last_gps_accuracy_m"),
                rs.getString("connectivity_state"),
                rs.getString("geo_compliance_state"),
                rs.getString("ptsa_health"),
                rs.getBoolean("nibss_up"),
                rs.getBoolean("upsl_up"),
                rs.getInt("consecutive_outside_count"),
                rs.getInt("consecutive_inside_count"),
                toInstant(rs.getObject("last_event_time", OffsetDateTime.class)),
                toInstant(rs.getObject("valid_from", OffsetDateTime.class)),
                toInstant(rs.getObject("valid_to", OffsetDateTime.class)));
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt != null ? odt.toInstant() : null;
    }

    public record SwapTerminalRequest(
            UUID currentAssignmentId,
            String newSerialNumber,
            String oem,
            String model,
            String ptspCode,
            Instant swapTime) {
    }

    private record OldAssignment(
            UUID id, String tid, UUID merchantId, Instant validFrom, Instant validTo,
            String ptspCode, String branchCode) {
    }

    private record StateRow(
            String connectivityState, String geoComplianceState, String ptsaHealth,
            Instant lastEventTime, int outsideCount, int insideCount,
            String serialNumber, String tid, String branchCode, String regionCode, Instant validTo) {
    }

    private record DetailRow(
            UUID assignmentId, String serialNumber, String tid, String oem, String model, String ptspCode,
            String merchantCode, String merchantName, String addressLine, String branchCode, String regionCode,
            BigDecimal registeredLat, BigDecimal registeredLon, BigDecimal lastLat, BigDecimal lastLon,
            BigDecimal lastDistanceM, BigDecimal lastGpsAccuracyM, String connectivityState,
            String geoComplianceState, String ptsaHealth, boolean nibssUp, boolean upslUp,
            int consecutiveOutside, int consecutiveInside, Instant lastEventTime,
            Instant validFrom, Instant validTo) {
    }
}
