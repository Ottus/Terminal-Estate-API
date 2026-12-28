package com.bank.pos.compliance.internal;

import com.bank.pos.audit.AuditPublicApi;
import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.auth.Role;
import com.bank.pos.estate.EstatePublicApi;
import com.bank.pos.estate.EstatePublicApi.PagedResponse;
import com.bank.pos.estate.EstatePublicApi.TerminalSummaryDto;
import com.bank.pos.journal.JournalPublicApi;
import com.bank.pos.journal.JournalPublicApi.ArchiveManifestDto;
import com.bank.pos.journal.JournalPublicApi.MissingJournalRow;
import com.bank.pos.shared.DomainExceptions.BadRequestException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/v1/compliance")
public class ComplianceExportController {

    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final EstatePublicApi estatePublicApi;
    private final JournalPublicApi journalPublicApi;
    private final AuditPublicApi auditPublicApi;

    public ComplianceExportController(
            EstatePublicApi estatePublicApi,
            JournalPublicApi journalPublicApi,
            AuditPublicApi auditPublicApi) {
        this.estatePublicApi = estatePublicApi;
        this.journalPublicApi = journalPublicApi;
        this.auditPublicApi = auditPublicApi;
    }

    @GetMapping("/export")
    @PreAuthorize("hasAnyRole('ADMIN', 'COMPLIANCE_AUDITOR', 'REGIONAL_OPS')")
    public ResponseEntity<Object> export(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestParam("type") String type,
            @RequestParam(name = "format", defaultValue = "csv") String format,
            @RequestParam(name = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(name = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        String normalizedType = asciiUpper(type.trim());
        String normalizedFormat = asciiLower(format.trim());
        if (!"csv".equals(normalizedFormat) && !"json".equals(normalizedFormat)) {
            throw new BadRequestException("Unsupported format; use csv or json");
        }
        if (actor.role() == Role.BRANCH_OPS) {
            throw new BadRequestException("Insufficient scope");
        }

        return switch (normalizedType) {
            case "GEO_BREACH" -> {
                PagedResponse<TerminalSummaryDto> data = estatePublicApi.listTerminals(
                        actor, null, "GEO_BREACH", null, null, false, 0, 100);
                yield respond(normalizedFormat, "geo-breaches", data.items(), () -> formatTerminalsCsv(data.items()));
            }
            case "PTSA_DEGRADED" -> {
                PagedResponse<TerminalSummaryDto> nibss = estatePublicApi.listTerminals(
                        actor, null, null, "NIBSS_DEGRADED", null, false, 0, 100);
                PagedResponse<TerminalSummaryDto> upsl = estatePublicApi.listTerminals(
                        actor, null, null, "UPSL_DEGRADED", null, false, 0, 100);
                PagedResponse<TerminalSummaryDto> both = estatePublicApi.listTerminals(
                        actor, null, null, "BOTH_DOWN", null, false, 0, 100);
                List<TerminalSummaryDto> combined = new java.util.ArrayList<>();
                combined.addAll(nibss.items());
                combined.addAll(upsl.items());
                combined.addAll(both.items());
                yield respond(normalizedFormat, "ptsa-degraded", combined, () -> formatTerminalsCsv(combined));
            }
            case "MISSING_JOURNALS" -> {
                List<MissingJournalRow> rows = journalPublicApi.listMissingJournalsForExport(actor, from, to);
                yield respond(normalizedFormat, "missing-journals", rows, () -> formatMissingCsv(rows));
            }
            case "ARCHIVE_MANIFESTS" -> {
                List<ArchiveManifestDto> rows = journalPublicApi.listManifestsForExport(actor, from, to);
                yield respond(normalizedFormat, "archive-manifests", rows, () -> formatManifestsCsv(rows));
            }
            default -> throw new BadRequestException(
                    "Unsupported type; use GEO_BREACH, PTSA_DEGRADED, MISSING_JOURNALS, or ARCHIVE_MANIFESTS");
        };
    }

    private ResponseEntity<Object> respond(
            String format, String fileSlug, Object jsonBody, java.util.function.Supplier<String> csvSupplier) {
        if ("json".equals(format)) {
            return ResponseEntity.ok()
                    .header("X-Content-Type-Options", "nosniff")
                    .body(jsonBody);
        }
        return ResponseEntity.ok()
                .contentType(TEXT_CSV_UTF8)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileSlug + ".csv\"")
                .header("X-Content-Type-Options", "nosniff")
                .body(csvSupplier.get());
    }

    private String formatTerminalsCsv(List<TerminalSummaryDto> items) {
        StringBuilder sb = new StringBuilder(
                "assignment_id,serial_number,tid,branch_code,region_code,ptsp_code,connectivity,geo_state,ptsa_health,distance_m\n");
        for (TerminalSummaryDto t : items) {
            sb.append(csv(t.assignmentId())).append(',')
                    .append(csv(t.serialNumber())).append(',')
                    .append(csv(t.tid())).append(',')
                    .append(csv(t.branchCode())).append(',')
                    .append(csv(t.regionCode())).append(',')
                    .append(csv(t.ptspCode())).append(',')
                    .append(csv(t.connectivityState())).append(',')
                    .append(csv(t.geoComplianceState())).append(',')
                    .append(csv(t.ptsaHealth())).append(',')
                    .append(csv(t.lastDistanceMeters()))
                    .append('\n');
        }
        return sb.toString();
    }

    private String formatMissingCsv(List<MissingJournalRow> rows) {
        StringBuilder sb = new StringBuilder(
                "assignment_id,journal_date,ptsp_code,branch_code,region_code,status,declared_count,ingested_count,cutoff_at\n");
        for (MissingJournalRow r : rows) {
            sb.append(csv(r.assignmentId())).append(',')
                    .append(csv(r.journalDate())).append(',')
                    .append(csv(r.ptspCode())).append(',')
                    .append(csv(r.branchCode())).append(',')
                    .append(csv(r.regionCode())).append(',')
                    .append(csv(r.status())).append(',')
                    .append(csv(r.declaredCount())).append(',')
                    .append(csv(r.ingestedCount())).append(',')
                    .append(csv(r.cutoffAt()))
                    .append('\n');
        }
        return sb.toString();
    }

    private String formatManifestsCsv(List<ArchiveManifestDto> rows) {
        StringBuilder sb = new StringBuilder(
                "id,assignment_id,journal_date,manifest_version,prev_digest,entry_count,approved_total,unsuccessful_total,sha256_digest,archived_by,archived_at\n");
        for (ArchiveManifestDto m : rows) {
            sb.append(csv(m.id())).append(',')
                    .append(csv(m.assignmentId())).append(',')
                    .append(csv(m.journalDate())).append(',')
                    .append(csv(m.manifestVersion())).append(',')
                    .append(csv(m.prevDigest())).append(',')
                    .append(csv(m.entryCount())).append(',')
                    .append(csv(m.approvedTotal())).append(',')
                    .append(csv(m.unsuccessfulTotal())).append(',')
                    .append(csv(m.sha256Digest())).append(',')
                    .append(csv(m.archivedBy())).append(',')
                    .append(csv(m.archivedAt()))
                    .append('\n');
        }
        return sb.toString();
    }

    private String csv(Object value) {
        return auditPublicApi.sanitizeCsvCell(value == null ? "" : value.toString());
    }

    private static String asciiUpper(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            sb.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c);
        }
        return sb.toString();
    }

    private static String asciiLower(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            sb.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return sb.toString();
    }
}
