package com.bank.pos.journal.internal;

import com.bank.pos.audit.AuditPublicApi;
import com.bank.pos.auth.AuthPublicApi;
import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.auth.Role;
import com.bank.pos.estate.EstatePublicApi;
import com.bank.pos.estate.EstatePublicApi.TerminalAssignmentView;
import com.bank.pos.journal.JournalPublicApi;
import com.bank.pos.shared.DomainExceptions.BadRequestException;
import com.bank.pos.shared.DomainExceptions.ResourceForbiddenException;
import com.bank.pos.shared.PiiRedactor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class JournalService implements JournalPublicApi {

    private static final HexFormat HEX = HexFormat.of();
    private static final Set<String> VALID_STATUSES =
            Set.of("APPROVED", "DECLINED", "TIMEOUT", "REVERSED", "NON_FINANCIAL");
    private static final Duration LATE_THRESHOLD = Duration.ofHours(24);
    private static final int BATCH_CHUNK_SIZE = 500;
    private static final String TRUST_BOUNDARY_NOTE =
            "Same-DB SHA-256 provides corruption detection and app-role safety only, "
                    + "NOT privileged-insider tamper evidence against a rogue DBA who modifies both rows and manifests. "
                    + "Production requires external WORM/HSM digest anchoring (note up-to-24h pre-anchor window).";

    private final JdbcTemplate jdbcTemplate;
    private final JdbcTemplate batchJdbcTemplate;
    private final TransactionTemplate batchTxTemplate;
    private final EstatePublicApi estatePublicApi;
    private final AuthPublicApi authPublicApi;
    private final AuditPublicApi auditPublicApi;
    private final String txHmacSecret;

    public JournalService(
            JdbcTemplate jdbcTemplate,
            @Qualifier("batchJdbcTemplate") JdbcTemplate batchJdbcTemplate,
            @Qualifier("batchTransactionManager") PlatformTransactionManager batchTransactionManager,
            EstatePublicApi estatePublicApi,
            AuthPublicApi authPublicApi,
            AuditPublicApi auditPublicApi,
            @Value("${app.security.jwt.tx-hmac-secret:dev-only-pos-tx-hmac-secret-change-in-prod-2026}") String txHmacSecret) {
        this.jdbcTemplate = jdbcTemplate;
        this.batchJdbcTemplate = batchJdbcTemplate;
        this.batchTxTemplate = new TransactionTemplate(batchTransactionManager);
        this.estatePublicApi = estatePublicApi;
        this.authPublicApi = authPublicApi;
        this.auditPublicApi = auditPublicApi;
        this.txHmacSecret = txHmacSecret;
    }

    /**
     * Three-phase batch ingest keeping pos-live-pool and pos-batch-pool strictly isolated:
     * 1. Read/validate (no open tx): 1 bulk assignment lookup + half-open [validFrom, validTo) match + pre-persistence PII redaction.
     * 2. Atomic write (batchTransactionManager on pos-batch-pool only): locks day rows, inserts hot/archive chunks, updates expected_terminal_days.
     * 3. Post-commit audit: publishes LATE_ARCHIVE_ADDENDUM audit events on pos-live-pool without holding a batch connection.
     */
    public BatchIngestResponse ingestBatch(AuthenticatedActor actor, BatchJournalRequest request) {
        if (request.entries().isEmpty() || request.entries().size() > 5_000) {
            throw new BadRequestException("Batch size must be between 1 and 5000");
        }

        // Phase 1: Validate inputs, bulk-resolve assignments in one query, and redact PII off-transaction.
        Set<String> serials = new LinkedHashSet<>();
        Instant minEventTime = null;
        Instant maxEventTime = null;
        for (JournalEntryInput raw : request.entries()) {
            String status = asciiUpper(raw.status().trim());
            if (!VALID_STATUSES.contains(status)) {
                throw new BadRequestException("Unsupported journal status: " + PiiRedactor.sanitizeLog(status));
            }
            if (raw.amount().signum() < 0) {
                throw new BadRequestException("Journal amount must not be negative");
            }
            serials.add(raw.serialNumber().trim());
            if (minEventTime == null || raw.eventTime().isBefore(minEventTime)) {
                minEventTime = raw.eventTime();
            }
            if (maxEventTime == null || raw.eventTime().isAfter(maxEventTime)) {
                maxEventTime = raw.eventTime();
            }
        }

        Map<String, List<TerminalAssignmentView>> assignmentsBySerial =
                estatePublicApi.findAssignmentsForSerialsInWindow(serials, minEventTime, maxEventTime);

        Instant receivedAt = Instant.now();
        List<PreparedEntry> preparedEntries = new ArrayList<>(request.entries().size());
        for (JournalEntryInput raw : request.entries()) {
            String serial = raw.serialNumber().trim();
            TerminalAssignmentView assignment = matchAssignmentAt(
                    assignmentsBySerial.getOrDefault(serial, List.of()), raw.eventTime());
            if (assignment == null) {
                throw new ResourceForbiddenException("Unknown or inactive terminal assignment");
            }

            String status = asciiUpper(raw.status().trim());
            BigDecimal normalizedAmt = raw.amount().setScale(2, RoundingMode.HALF_EVEN);
            String currency = asciiUpper(raw.currency().trim());
            LocalDate journalDate = raw.eventTime().atZone(ZoneOffset.UTC).toLocalDate();
            boolean late = receivedAt.isAfter(raw.eventTime().plus(LATE_THRESHOLD));

            // Pre-persistence redaction + domain-separated HMAC correlation token (zero raw PANs in DB/logs).
            String redactedSummary = truncate(PiiRedactor.redactText(raw.summary()), 500);
            String maskedCard = PiiRedactor.maskCardLast4(raw.cardReference());
            String hmacToken = PiiRedactor.computeTxHmacToken(txHmacSecret, raw.cardReference());

            preparedEntries.add(new PreparedEntry(
                    UUID.randomUUID(),
                    assignment.assignmentId(),
                    assignment.serialNumber(),
                    assignment.tid(),
                    assignment.branchCode(),
                    assignment.regionCode(),
                    assignment.ptspCode(),
                    journalDate,
                    raw.sourceEntryId().trim(),
                    raw.eventTime(),
                    receivedAt,
                    asciiUpper(raw.txType().trim()),
                    normalizedAmt,
                    currency,
                    status,
                    raw.rrn() != null ? truncate(PiiRedactor.redactText(raw.rrn()), 40) : null,
                    hmacToken,
                    maskedCard,
                    redactedSummary,
                    late));
        }

        // Phase 2: Single atomic transaction bound exclusively to pos-batch-pool.
        String actorRef = actor.userId().toString();
        BatchWriteOutcome outcome = batchTxTemplate.execute(txStatus ->
                writeBatchAtomically(actorRef, request.declaredCount(), preparedEntries));
        if (outcome == null) {
            throw new IllegalStateException("Batch write transaction returned no outcome");
        }

        // Phase 3: Emit addendum audit notifications after pos-batch-pool commit (never mix pools mid-tx).
        for (PendingAuditEvent auditEvent : outcome.pendingAudits()) {
            auditPublicApi.appendAuditEvent(
                    "JOURNAL", actorRef, auditEvent.action(), auditEvent.payloadJson());
        }

        return outcome.response();
    }

    private BatchWriteOutcome writeBatchAtomically(
            String actorRef, Integer declaredCount, List<PreparedEntry> preparedEntries) {
        Set<DayKey> touchedDays = preparedEntries.stream()
                .map(e -> new DayKey(e.assignmentId(), e.journalDate()))
                .collect(Collectors.toSet());
        Map<DayKey, String> lockedDayStatuses = lockExpectedDayStatuses(batchJdbcTemplate, touchedDays);

        List<PreparedEntry> hotEntries = new ArrayList<>();
        List<PreparedEntry> lateArchiveEntries = new ArrayList<>();
        for (PreparedEntry entry : preparedEntries) {
            DayKey key = new DayKey(entry.assignmentId(), entry.journalDate());
            if ("ARCHIVED".equals(lockedDayStatuses.get(key))) {
                lateArchiveEntries.add(entry);
            } else {
                hotEntries.add(entry);
            }
        }

        int hotInserted = insertHotEntriesChunked(hotEntries);
        List<PendingAuditEvent> pendingAudits =
                appendLateArchiveAddenda(batchJdbcTemplate, actorRef, lateArchiveEntries);

        // Update expected_terminal_days counters atomically on pos-batch-pool in deterministic lock order.
        Map<DayKey, List<PreparedEntry>> groupedHot = hotEntries.stream()
                .collect(Collectors.groupingBy(e -> new DayKey(e.assignmentId(), e.journalDate())));
        List<DayKey> sortedHotDays = new ArrayList<>(groupedHot.keySet());
        sortedHotDays.sort(Comparator.comparing(DayKey::assignmentId).thenComparing(DayKey::journalDate));

        for (DayKey dayKey : sortedHotDays) {
            PreparedEntry sample = groupedHot.get(dayKey).getFirst();
            Instant cutoff = sample.journalDate().plusDays(1).atStartOfDay().plusHours(6).toInstant(ZoneOffset.UTC);
            batchJdbcTemplate.update("""
                    INSERT INTO journal.expected_terminal_days
                        (id, terminal_assignment_id, journal_date, ptsp_code, branch_code, region_code,
                         status, declared_count, ingested_count, cutoff_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'COMPLETE', ?, 0, ?, now())
                    ON CONFLICT (terminal_assignment_id, journal_date) DO NOTHING
                    """,
                    UUID.randomUUID(), sample.assignmentId(), Date.valueOf(sample.journalDate()),
                    sample.ptspCode(), sample.branchCode(), sample.regionCode(),
                    declaredCount, Timestamp.from(cutoff));

            Integer actualCount = batchJdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM journal.journals_hot
                     WHERE terminal_assignment_id = ? AND journal_date = ?
                    """, Integer.class, sample.assignmentId(), Date.valueOf(sample.journalDate()));
            int countVal = actualCount != null ? actualCount : 0;
            String nextStatus = (declaredCount != null && countVal < declaredCount)
                    ? "PARTIAL"
                    : "COMPLETE";
            batchJdbcTemplate.update("""
                    UPDATE journal.expected_terminal_days
                       SET ingested_count = ?,
                           declared_count = COALESCE(?, declared_count),
                           status = CASE WHEN status = 'ARCHIVED' THEN 'ARCHIVED' ELSE ? END,
                           updated_at = now()
                     WHERE terminal_assignment_id = ? AND journal_date = ?
                    """,
                    countVal, declaredCount, nextStatus,
                    sample.assignmentId(), Date.valueOf(sample.journalDate()));
        }

        BatchIngestResponse response = new BatchIngestResponse(
                preparedEntries.size(),
                hotInserted,
                hotEntries.size() - hotInserted,
                pendingAudits.size());
        return new BatchWriteOutcome(response, pendingAudits);
    }

    @Transactional(readOnly = true)
    public TerminalJournalView getTerminalJournals(
            AuthenticatedActor actor, UUID assignmentId, LocalDate journalDate) {
        TerminalAssignmentView assignment = estatePublicApi.findAssignmentById(assignmentId)
                .orElseThrow(() -> new ResourceForbiddenException("Access denied"));
        authPublicApi.requireBranchAccess(actor, assignment.branchCode(), assignment.regionCode());

        List<JournalEntryDto> hot = jdbcTemplate.query("""
                SELECT id, source_entry_id, event_time, received_at, tx_type, amount, currency,
                       status, rrn, tx_hmac_token, masked_card, redacted_summary, late_arrival,
                       'HOT' AS storage_tier
                  FROM journal.journals_hot
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                 ORDER BY event_time ASC, source_entry_id ASC
                """, this::mapEntryDto, assignmentId, Date.valueOf(journalDate));

        List<JournalEntryDto> archived = jdbcTemplate.query("""
                SELECT id, source_entry_id, event_time, received_at, tx_type, amount, currency,
                       status, rrn, tx_hmac_token, masked_card, redacted_summary, late_arrival,
                       'ARCHIVE' AS storage_tier
                  FROM journal.journals_archive
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                 ORDER BY event_time ASC, source_entry_id ASC
                """, this::mapEntryDto, assignmentId, Date.valueOf(journalDate));

        List<JournalEntryDto> combined = new ArrayList<>(hot.size() + archived.size());
        combined.addAll(hot);
        combined.addAll(archived);
        combined.sort(Comparator.comparing(JournalEntryDto::eventTime)
                .thenComparing(JournalEntryDto::sourceEntryId));

        BigDecimal attempted = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal approved = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal unsuccessful = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
        for (JournalEntryDto e : combined) {
            if (!"NON_FINANCIAL".equals(e.status())) {
                attempted = attempted.add(e.amount());
            }
            if ("APPROVED".equals(e.status())) {
                approved = approved.add(e.amount());
            } else if ("DECLINED".equals(e.status()) || "TIMEOUT".equals(e.status()) || "REVERSED".equals(e.status())) {
                unsuccessful = unsuccessful.add(e.amount());
            }
        }
        BigDecimal discrepancy = attempted.subtract(approved);

        String dayStatus = lookupExpectedDayStatus(assignmentId, journalDate);
        List<ArchiveManifestDto> manifests = fetchManifests(assignmentId, journalDate);

        return new TerminalJournalView(
                assignmentId,
                assignment.serialNumber(),
                assignment.tid(),
                assignment.branchCode(),
                journalDate,
                dayStatus != null ? dayStatus : (combined.isEmpty() ? "NONE" : "UNTRACKED"),
                attempted,
                approved,
                unsuccessful,
                discrepancy,
                combined,
                manifests);
    }

    /**
     * Multi-pod safe hot -> archive rollover using FOR UPDATE SKIP LOCKED.
     * Verifies archive count matches hot count before removing rows from journals_hot.
     */
    @Transactional
    public ArchiveDayResult archiveTerminalDay(AuthenticatedActor actor, UUID assignmentId, LocalDate journalDate) {
        TerminalAssignmentView assignment = estatePublicApi.findAssignmentById(assignmentId)
                .orElseThrow(() -> new ResourceForbiddenException("Access denied"));
        authPublicApi.requireBranchAccess(actor, assignment.branchCode(), assignment.regionCode());

        List<String> locked = jdbcTemplate.query("""
                SELECT status
                  FROM journal.expected_terminal_days
                 WHERE terminal_assignment_id = ?
                   AND journal_date = ?
                   AND status <> 'ARCHIVED'
                   FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> rs.getString("status"),
                assignmentId, Date.valueOf(journalDate));

        if (locked.isEmpty()) {
            return new ArchiveDayResult(assignmentId, journalDate, false, 0, null, 0);
        }

        List<PreparedEntry> hotRows = jdbcTemplate.query("""
                SELECT id, terminal_assignment_id, serial_number, tid, branch_code, region_code,
                       journal_date, source_entry_id, event_time, received_at, tx_type, amount,
                       currency, status, rrn, tx_hmac_token, masked_card, redacted_summary, late_arrival
                  FROM journal.journals_hot
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                 ORDER BY event_time ASC, source_entry_id ASC
                """, (rs, rowNum) -> mapPrepared(rs, assignment.ptspCode()),
                assignmentId, Date.valueOf(journalDate));

        if (hotRows.isEmpty()) {
            return new ArchiveDayResult(assignmentId, journalDate, false, 0, null, 0);
        }

        ManifestHeader prev = fetchLatestManifest(jdbcTemplate, assignmentId, journalDate);
        int nextVersion = prev == null ? 1 : prev.manifestVersion() + 1;
        String prevDigest = prev == null ? null : prev.sha256Digest();
        String digest = computeCanonicalDigest(prevDigest, hotRows);
        BigDecimal approvedTotal = sumByStatus(hotRows, true);
        BigDecimal unsuccessfulTotal = sumByStatus(hotRows, false);
        UUID manifestId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO journal.archive_manifests (
                    id, terminal_assignment_id, journal_date, manifest_version, prev_digest,
                    entry_count, approved_total, unsuccessful_total, sha256_digest, archived_by
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                manifestId, assignmentId, Date.valueOf(journalDate), nextVersion, prevDigest,
                hotRows.size(), approvedTotal, unsuccessfulTotal, digest, actor.userId().toString());

        int archivedInserted = insertArchiveRows(jdbcTemplate, manifestId, hotRows);
        if (archivedInserted != hotRows.size()) {
            throw new IllegalStateException("Archive count mismatch: refusing to delete hot journal rows");
        }

        jdbcTemplate.update("""
                DELETE FROM journal.journals_hot
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                """, assignmentId, Date.valueOf(journalDate));

        jdbcTemplate.update("""
                UPDATE journal.expected_terminal_days
                   SET status = 'ARCHIVED', ingested_count = ?, updated_at = now()
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                """, archivedInserted, assignmentId, Date.valueOf(journalDate));

        auditPublicApi.appendAuditEvent(
                "JOURNAL",
                actor.userId().toString(),
                "JOURNAL_DAY_ARCHIVED",
                "{\"assignmentId\":\"" + assignmentId + "\",\"date\":\"" + journalDate
                        + "\",\"manifestVersion\":" + nextVersion + ",\"count\":" + archivedInserted + "}");

        return new ArchiveDayResult(assignmentId, journalDate, true, archivedInserted, digest, nextVersion);
    }

    @Transactional(readOnly = true)
    public JournalVerifyResponse verifyArchivedDay(
            AuthenticatedActor actor, UUID assignmentId, LocalDate journalDate) {
        TerminalAssignmentView assignment = estatePublicApi.findAssignmentById(assignmentId)
                .orElseThrow(() -> new ResourceForbiddenException("Access denied"));
        authPublicApi.requireBranchAccess(actor, assignment.branchCode(), assignment.regionCode());

        List<ArchiveManifestDto> manifests = fetchManifests(assignmentId, journalDate);
        if (manifests.isEmpty()) {
            return new JournalVerifyResponse(
                    assignmentId, journalDate, false, false, 0, "No archive manifests found for date", TRUST_BOUNDARY_NOTE);
        }

        String expectedPrev = null;
        int expectedVer = 1;
        for (ArchiveManifestDto m : manifests) {
            if (m.manifestVersion() != expectedVer) {
                return failVerify(assignmentId, journalDate, manifests.size(), "Manifest version gap detected");
            }
            if ((expectedPrev == null && m.prevDigest() != null)
                    || (expectedPrev != null && !constantTimeEquals(expectedPrev, m.prevDigest()))) {
                return failVerify(assignmentId, journalDate, manifests.size(), "Manifest prev_digest chain broken");
            }
            List<PreparedEntry> rows = jdbcTemplate.query("""
                    SELECT id, terminal_assignment_id, serial_number, tid, branch_code, region_code,
                           journal_date, source_entry_id, event_time, received_at, tx_type, amount,
                           currency, status, rrn, tx_hmac_token, masked_card, redacted_summary, late_arrival
                      FROM journal.journals_archive
                     WHERE manifest_id = ?
                     ORDER BY event_time ASC, source_entry_id ASC
                    """, (rs, rowNum) -> mapPrepared(rs, assignment.ptspCode()), m.id());

            if (rows.size() != m.entryCount()) {
                return failVerify(assignmentId, journalDate, manifests.size(),
                        "Row count mismatch on manifest v" + m.manifestVersion());
            }
            BigDecimal actualApproved = sumByStatus(rows, true);
            BigDecimal actualUnsuccessful = sumByStatus(rows, false);
            if (actualApproved.compareTo(m.approvedTotal()) != 0
                    || actualUnsuccessful.compareTo(m.unsuccessfulTotal()) != 0) {
                return failVerify(assignmentId, journalDate, manifests.size(),
                        "Monetary total mismatch on manifest v" + m.manifestVersion());
            }
            String recomputed = computeCanonicalDigest(m.prevDigest(), rows);
            if (!constantTimeEquals(recomputed, m.sha256Digest())) {
                return failVerify(assignmentId, journalDate, manifests.size(),
                        "SHA-256 digest mismatch on manifest v" + m.manifestVersion());
            }
            expectedPrev = m.sha256Digest();
            expectedVer++;
        }

        return new JournalVerifyResponse(
                assignmentId, journalDate, true, false, manifests.size(),
                "All manifest versions verified intact", TRUST_BOUNDARY_NOTE);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MissingJournalRow> listMissingJournalsForExport(
            AuthenticatedActor actor, LocalDate fromDate, LocalDate toDate) {
        String branchFilter = actor.role() == Role.BRANCH_OPS ? actor.branchCode() : null;
        String regionFilter = actor.role() == Role.REGIONAL_OPS ? actor.regionCode() : null;
        Date fromSql = fromDate != null ? Date.valueOf(fromDate) : null;
        Date toSql = toDate != null ? Date.valueOf(toDate) : null;

        return jdbcTemplate.query("""
                SELECT terminal_assignment_id, journal_date, ptsp_code, branch_code, region_code,
                       status, declared_count, ingested_count, cutoff_at
                  FROM journal.expected_terminal_days
                 WHERE status IN ('MISSING', 'PARTIAL', 'PENDING')
                   AND (CAST(? AS VARCHAR) IS NULL OR branch_code = ?)
                   AND (CAST(? AS VARCHAR) IS NULL OR region_code = ?)
                   AND (CAST(? AS DATE) IS NULL OR journal_date >= ?)
                   AND (CAST(? AS DATE) IS NULL OR journal_date <= ?)
                 ORDER BY journal_date DESC, branch_code ASC
                 LIMIT 5000
                """,
                (rs, rowNum) -> new MissingJournalRow(
                        rs.getObject("terminal_assignment_id", UUID.class),
                        rs.getObject("journal_date", LocalDate.class),
                        rs.getString("ptsp_code"),
                        rs.getString("branch_code"),
                        rs.getString("region_code"),
                        rs.getString("status"),
                        (Integer) rs.getObject("declared_count"),
                        rs.getInt("ingested_count"),
                        rs.getObject("cutoff_at", OffsetDateTime.class).toInstant()),
                branchFilter, branchFilter, regionFilter, regionFilter, fromSql, fromSql, toSql, toSql);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ArchiveManifestDto> listManifestsForExport(
            AuthenticatedActor actor, LocalDate fromDate, LocalDate toDate) {
        Date fromSql = fromDate != null ? Date.valueOf(fromDate) : null;
        Date toSql = toDate != null ? Date.valueOf(toDate) : null;
        List<ArchiveManifestDto> all = jdbcTemplate.query("""
                SELECT id, terminal_assignment_id, journal_date, manifest_version, prev_digest,
                       entry_count, approved_total, unsuccessful_total, sha256_digest, archived_by, archived_at
                  FROM journal.archive_manifests
                 WHERE (CAST(? AS DATE) IS NULL OR journal_date >= ?)
                   AND (CAST(? AS DATE) IS NULL OR journal_date <= ?)
                 ORDER BY journal_date DESC, manifest_version ASC
                 LIMIT 5000
                """, this::mapManifestDto, fromSql, fromSql, toSql, toSql);
        if (actor.role() == Role.ADMIN || actor.role() == Role.COMPLIANCE_AUDITOR) {
            return all;
        }
        return all.stream()
                .filter(m -> estatePublicApi.findAssignmentById(m.assignmentId())
                        .map(a -> actor.role() == Role.REGIONAL_OPS
                                ? a.regionCode().equals(actor.regionCode())
                                : a.branchCode().equals(actor.branchCode()))
                        .orElse(false))
                .toList();
    }

    private int insertHotEntriesChunked(List<PreparedEntry> entries) {
        int totalInserted = 0;
        for (int i = 0; i < entries.size(); i += BATCH_CHUNK_SIZE) {
            List<PreparedEntry> chunk = entries.subList(i, Math.min(entries.size(), i + BATCH_CHUNK_SIZE));
            int[] counts = batchJdbcTemplate.batchUpdate("""
                    INSERT INTO journal.journals_hot (
                        id, terminal_assignment_id, serial_number, tid, branch_code, region_code,
                        journal_date, source_entry_id, event_time, received_at, tx_type, amount,
                        currency, status, rrn, tx_hmac_token, masked_card, redacted_summary, late_arrival
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (terminal_assignment_id, journal_date, source_entry_id) DO NOTHING
                    """, chunk, chunk.size(), (ps, e) -> {
                ps.setObject(1, e.id());
                ps.setObject(2, e.assignmentId());
                ps.setString(3, e.serialNumber());
                ps.setString(4, e.tid());
                ps.setString(5, e.branchCode());
                ps.setString(6, e.regionCode());
                ps.setDate(7, Date.valueOf(e.journalDate()));
                ps.setString(8, e.sourceEntryId());
                ps.setTimestamp(9, Timestamp.from(e.eventTime()));
                ps.setTimestamp(10, Timestamp.from(e.receivedAt()));
                ps.setString(11, e.txType());
                ps.setBigDecimal(12, e.amount());
                ps.setString(13, e.currency());
                ps.setString(14, e.status());
                ps.setString(15, e.rrn());
                ps.setString(16, e.txHmacToken());
                ps.setString(17, e.maskedCard());
                ps.setString(18, e.redactedSummary());
                ps.setBoolean(19, e.lateArrival());
            })[0];
            for (int c : counts) {
                if (c > 0) {
                    totalInserted += c;
                }
            }
        }
        return totalInserted;
    }

    private List<PendingAuditEvent> appendLateArchiveAddenda(
            JdbcTemplate targetJdbc, String actorRef, List<PreparedEntry> lateEntries) {
        if (lateEntries.isEmpty()) {
            return List.of();
        }
        Map<DayKey, List<PreparedEntry>> grouped = lateEntries.stream()
                .collect(Collectors.groupingBy(e -> new DayKey(e.assignmentId(), e.journalDate())));
        List<DayKey> sortedKeys = new ArrayList<>(grouped.keySet());
        sortedKeys.sort(Comparator.comparing(DayKey::assignmentId).thenComparing(DayKey::journalDate));

        List<PendingAuditEvent> pendingAudits = new ArrayList<>(sortedKeys.size());
        for (DayKey key : sortedKeys) {
            List<PreparedEntry> rows = new ArrayList<>(grouped.get(key));
            rows.sort(Comparator.comparing(PreparedEntry::eventTime).thenComparing(PreparedEntry::sourceEntryId));

            // Row lock already held by lockExpectedDayStatuses; fetch latest manifest version atomically on batch pool.
            ManifestHeader prev = fetchLatestManifest(targetJdbc, key.assignmentId(), key.journalDate());
            int nextVersion = prev == null ? 1 : prev.manifestVersion() + 1;
            String prevDigest = prev == null ? null : prev.sha256Digest();
            String digest = computeCanonicalDigest(prevDigest, rows);
            UUID manifestId = UUID.randomUUID();

            targetJdbc.update("""
                    INSERT INTO journal.archive_manifests (
                        id, terminal_assignment_id, journal_date, manifest_version, prev_digest,
                        entry_count, approved_total, unsuccessful_total, sha256_digest, archived_by
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    manifestId, key.assignmentId(), Date.valueOf(key.journalDate()), nextVersion, prevDigest,
                    rows.size(), sumByStatus(rows, true), sumByStatus(rows, false), digest, actorRef);

            insertArchiveRows(targetJdbc, manifestId, rows);
            pendingAudits.add(new PendingAuditEvent(
                    "LATE_ARCHIVE_ADDENDUM",
                    "{\"assignmentId\":\"" + key.assignmentId() + "\",\"date\":\"" + key.journalDate()
                            + "\",\"manifestVersion\":" + nextVersion + ",\"count\":" + rows.size() + "}"));
        }
        return pendingAudits;
    }

    private int insertArchiveRows(JdbcTemplate targetJdbc, UUID manifestId, List<PreparedEntry> rows) {
        int total = 0;
        int[][] results = targetJdbc.batchUpdate("""
                INSERT INTO journal.journals_archive (
                    id, manifest_id, terminal_assignment_id, serial_number, tid, branch_code, region_code,
                    journal_date, source_entry_id, event_time, received_at, tx_type, amount,
                    currency, status, rrn, tx_hmac_token, masked_card, redacted_summary, late_arrival
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (terminal_assignment_id, journal_date, source_entry_id) DO NOTHING
                """, rows, rows.size(), (ps, e) -> {
            ps.setObject(1, e.id());
            ps.setObject(2, manifestId);
            ps.setObject(3, e.assignmentId());
            ps.setString(4, e.serialNumber());
            ps.setString(5, e.tid());
            ps.setString(6, e.branchCode());
            ps.setString(7, e.regionCode());
            ps.setDate(8, Date.valueOf(e.journalDate()));
            ps.setString(9, e.sourceEntryId());
            ps.setTimestamp(10, Timestamp.from(e.eventTime()));
            ps.setTimestamp(11, Timestamp.from(e.receivedAt()));
            ps.setString(12, e.txType());
            ps.setBigDecimal(13, e.amount());
            ps.setString(14, e.currency());
            ps.setString(15, e.status());
            ps.setString(16, e.rrn());
            ps.setString(17, e.txHmacToken());
            ps.setString(18, e.maskedCard());
            ps.setString(19, e.redactedSummary());
            ps.setBoolean(20, e.lateArrival());
        });
        for (int[] batch : results) {
            for (int c : batch) {
                if (c > 0) {
                    total += c;
                }
            }
        }
        return total;
    }

    private Map<DayKey, String> lockExpectedDayStatuses(JdbcTemplate targetJdbc, Set<DayKey> touchedDays) {
        if (touchedDays.isEmpty()) {
            return Map.of();
        }
        Set<UUID> assignmentIds = new LinkedHashSet<>();
        LocalDate minDate = null;
        LocalDate maxDate = null;
        for (DayKey key : touchedDays) {
            assignmentIds.add(key.assignmentId());
            if (minDate == null || key.journalDate().isBefore(minDate)) {
                minDate = key.journalDate();
            }
            if (maxDate == null || key.journalDate().isAfter(maxDate)) {
                maxDate = key.journalDate();
            }
        }
        UUID[] idArray = assignmentIds.toArray(UUID[]::new);
        Date minSql = Date.valueOf(minDate);
        Date maxSql = Date.valueOf(maxDate);

        return targetJdbc.execute((Connection conn) -> {
            Array pgArray = conn.createArrayOf("uuid", idArray);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT terminal_assignment_id, journal_date, status
                      FROM journal.expected_terminal_days
                     WHERE terminal_assignment_id = ANY(?)
                       AND journal_date >= ?
                       AND journal_date <= ?
                     ORDER BY terminal_assignment_id ASC, journal_date ASC
                       FOR UPDATE
                    """)) {
                ps.setArray(1, pgArray);
                ps.setDate(2, minSql);
                ps.setDate(3, maxSql);
                Map<DayKey, String> statuses = new HashMap<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        DayKey key = new DayKey(
                                rs.getObject("terminal_assignment_id", UUID.class),
                                rs.getObject("journal_date", LocalDate.class));
                        if (touchedDays.contains(key)) {
                            statuses.put(key, rs.getString("status"));
                        }
                    }
                }
                return statuses;
            } finally {
                pgArray.free();
            }
        });
    }

    private static TerminalAssignmentView matchAssignmentAt(
            List<TerminalAssignmentView> candidates, Instant eventTime) {
        for (TerminalAssignmentView view : candidates) {
            boolean onOrAfterStart = !eventTime.isBefore(view.validFrom());
            boolean beforeEnd = view.validTo() == null || eventTime.isBefore(view.validTo());
            if (onOrAfterStart && beforeEnd) {
                return view;
            }
        }
        return null;
    }

    private String lookupExpectedDayStatus(UUID assignmentId, LocalDate date) {
        List<String> rows = jdbcTemplate.queryForList("""
                SELECT status FROM journal.expected_terminal_days
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                """, String.class, assignmentId, Date.valueOf(date));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private ManifestHeader fetchLatestManifest(JdbcTemplate targetJdbc, UUID assignmentId, LocalDate date) {
        List<ManifestHeader> list = targetJdbc.query("""
                SELECT manifest_version, sha256_digest
                  FROM journal.archive_manifests
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                 ORDER BY manifest_version DESC
                 LIMIT 1
                """,
                (rs, rowNum) -> new ManifestHeader(rs.getInt("manifest_version"), rs.getString("sha256_digest").trim()),
                assignmentId, Date.valueOf(date));
        return list.isEmpty() ? null : list.getFirst();
    }

    private List<ArchiveManifestDto> fetchManifests(UUID assignmentId, LocalDate date) {
        return jdbcTemplate.query("""
                SELECT id, terminal_assignment_id, journal_date, manifest_version, prev_digest,
                       entry_count, approved_total, unsuccessful_total, sha256_digest, archived_by, archived_at
                  FROM journal.archive_manifests
                 WHERE terminal_assignment_id = ? AND journal_date = ?
                 ORDER BY manifest_version ASC
                """, this::mapManifestDto, assignmentId, Date.valueOf(date));
    }

    private ArchiveManifestDto mapManifestDto(ResultSet rs, int rowNum) throws SQLException {
        String prev = rs.getString("prev_digest");
        return new ArchiveManifestDto(
                rs.getObject("id", UUID.class),
                rs.getObject("terminal_assignment_id", UUID.class),
                rs.getObject("journal_date", LocalDate.class),
                rs.getInt("manifest_version"),
                prev != null ? prev.trim() : null,
                rs.getInt("entry_count"),
                rs.getBigDecimal("approved_total"),
                rs.getBigDecimal("unsuccessful_total"),
                rs.getString("sha256_digest").trim(),
                rs.getString("archived_by"),
                rs.getObject("archived_at", OffsetDateTime.class).toInstant());
    }

    private JournalEntryDto mapEntryDto(ResultSet rs, int rowNum) throws SQLException {
        String hmac = rs.getString("tx_hmac_token");
        return new JournalEntryDto(
                rs.getObject("id", UUID.class),
                rs.getString("source_entry_id"),
                rs.getObject("event_time", OffsetDateTime.class).toInstant(),
                rs.getObject("received_at", OffsetDateTime.class).toInstant(),
                rs.getString("tx_type"),
                rs.getBigDecimal("amount"),
                rs.getString("currency").trim(),
                rs.getString("status"),
                rs.getString("rrn"),
                hmac != null ? hmac.trim() : null,
                rs.getString("masked_card"),
                rs.getString("redacted_summary"),
                rs.getBoolean("late_arrival"),
                rs.getString("storage_tier"));
    }

    private PreparedEntry mapPrepared(ResultSet rs, String ptspCode) throws SQLException {
        String hmac = rs.getString("tx_hmac_token");
        return new PreparedEntry(
                rs.getObject("id", UUID.class),
                rs.getObject("terminal_assignment_id", UUID.class),
                rs.getString("serial_number"),
                rs.getString("tid").trim(),
                rs.getString("branch_code"),
                rs.getString("region_code"),
                ptspCode,
                rs.getObject("journal_date", LocalDate.class),
                rs.getString("source_entry_id"),
                rs.getObject("event_time", OffsetDateTime.class).toInstant(),
                rs.getObject("received_at", OffsetDateTime.class).toInstant(),
                rs.getString("tx_type"),
                rs.getBigDecimal("amount").setScale(2, RoundingMode.HALF_EVEN),
                rs.getString("currency").trim(),
                rs.getString("status"),
                rs.getString("rrn"),
                hmac != null ? hmac.trim() : null,
                rs.getString("masked_card"),
                rs.getString("redacted_summary"),
                rs.getBoolean("late_arrival"));
    }

    static String computeCanonicalDigest(String prevDigest, List<PreparedEntry> orderedRows) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            updateLp(md, prevDigest == null ? "GENESIS" : prevDigest);
            updateLp(md, Integer.toString(orderedRows.size()));
            for (PreparedEntry r : orderedRows) {
                updateLp(md, r.id().toString());
                updateLp(md, r.sourceEntryId());
                updateLp(md, DateTimeFormatter.ISO_INSTANT.format(r.eventTime().truncatedTo(ChronoUnit.MICROS)));
                updateLp(md, r.amount().toPlainString());
                updateLp(md, r.currency());
                updateLp(md, r.status());
                updateLp(md, r.rrn() == null ? "" : r.rrn());
                updateLp(md, r.txHmacToken() == null ? "" : r.txHmacToken());
                updateLp(md, r.redactedSummary());
            }
            return HEX.formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void updateLp(MessageDigest md, String value) {
        String framed = value.length() + ":" + value + "|";
        md.update(framed.getBytes(StandardCharsets.UTF_8));
    }

    private static BigDecimal sumByStatus(List<PreparedEntry> rows, boolean approvedOnly) {
        BigDecimal total = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
        for (PreparedEntry r : rows) {
            if (approvedOnly && "APPROVED".equals(r.status())) {
                total = total.add(r.amount());
            } else if (!approvedOnly
                    && ("DECLINED".equals(r.status()) || "TIMEOUT".equals(r.status()) || "REVERSED".equals(r.status()))) {
                total = total.add(r.amount());
            }
        }
        return total;
    }

    private static JournalVerifyResponse failVerify(UUID assignmentId, LocalDate date, int count, String reason) {
        return new JournalVerifyResponse(assignmentId, date, false, true, count, reason, TRUST_BOUNDARY_NOTE);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String asciiUpper(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            sb.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c);
        }
        return sb.toString();
    }

    public record JournalEntryInput(
            String serialNumber,
            String sourceEntryId,
            Instant eventTime,
            String txType,
            BigDecimal amount,
            String currency,
            String status,
            String rrn,
            String cardReference,
            String summary) {
    }

    public record BatchJournalRequest(Integer declaredCount, List<JournalEntryInput> entries) {
        public BatchJournalRequest {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    public record BatchIngestResponse(
            int received, int hotInserted, int deduplicated, int lateAddendumManifests) {
    }

    public record JournalEntryDto(
            UUID id, String sourceEntryId, Instant eventTime, Instant receivedAt,
            String txType, BigDecimal amount, String currency, String status,
            String rrn, String txHmacToken, String maskedCard, String redactedSummary,
            boolean lateArrival, String storageTier) {
    }

    public record TerminalJournalView(
            UUID assignmentId, String serialNumber, String tid, String branchCode,
            LocalDate journalDate, String dayStatus,
            BigDecimal attemptedTotal, BigDecimal approvedTotal,
            BigDecimal unsuccessfulTotal, BigDecimal discrepancyAmount,
            List<JournalEntryDto> entries, List<ArchiveManifestDto> archiveManifests) {
        public TerminalJournalView {
            entries = entries == null ? List.of() : List.copyOf(entries);
            archiveManifests = archiveManifests == null ? List.of() : List.copyOf(archiveManifests);
        }
    }

    public record ArchiveDayResult(
            UUID assignmentId, LocalDate journalDate, boolean archived,
            int archivedEntries, String sha256Digest, int manifestVersion) {
    }

    public record JournalVerifyResponse(
            UUID assignmentId, LocalDate journalDate, boolean verified, boolean tampered,
            int manifestCount, String detail, String trustBoundaryNote) {
    }

    private record DayKey(UUID assignmentId, LocalDate journalDate) {
    }

    private record PendingAuditEvent(String action, String payloadJson) {
    }

    private record BatchWriteOutcome(BatchIngestResponse response, List<PendingAuditEvent> pendingAudits) {
    }

    private record ManifestHeader(int manifestVersion, String sha256Digest) {
    }

    record PreparedEntry(
            UUID id, UUID assignmentId, String serialNumber, String tid,
            String branchCode, String regionCode, String ptspCode,
            LocalDate journalDate, String sourceEntryId, Instant eventTime, Instant receivedAt,
            String txType, BigDecimal amount, String currency, String status,
            String rrn, String txHmacToken, String maskedCard, String redactedSummary, boolean lateArrival) {
    }
}
