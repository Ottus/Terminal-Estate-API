package com.bank.pos.journal.internal;

import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.journal.JournalPublicApi.MissingJournalRow;
import com.bank.pos.journal.internal.JournalService.ArchiveDayResult;
import com.bank.pos.journal.internal.JournalService.BatchIngestResponse;
import com.bank.pos.journal.internal.JournalService.BatchJournalRequest;
import com.bank.pos.journal.internal.JournalService.JournalVerifyResponse;
import com.bank.pos.journal.internal.JournalService.TerminalJournalView;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/journals")
public class JournalController {

    private final JournalService journalService;

    public JournalController(JournalService journalService) {
        this.journalService = journalService;
    }

    @PostMapping("/batch")
    @PreAuthorize("hasAnyRole('ADMIN', 'COMPLIANCE_AUDITOR')")
    public ResponseEntity<BatchIngestResponse> ingestBatch(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody BatchJournalRequest request) {
        return ResponseEntity.ok(journalService.ingestBatch(actor, request));
    }

    @GetMapping("/terminals/{assignmentId}")
    public ResponseEntity<TerminalJournalView> getTerminalJournals(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable("assignmentId") UUID assignmentId,
            @RequestParam("date") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate journalDate) {
        return ResponseEntity.ok(journalService.getTerminalJournals(actor, assignmentId, journalDate));
    }

    @PostMapping("/terminals/{assignmentId}/archive")
    @PreAuthorize("hasAnyRole('ADMIN', 'COMPLIANCE_AUDITOR')")
    public ResponseEntity<ArchiveDayResult> archiveDay(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable("assignmentId") UUID assignmentId,
            @RequestParam("date") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate journalDate) {
        return ResponseEntity.ok(journalService.archiveTerminalDay(actor, assignmentId, journalDate));
    }

    @GetMapping("/terminals/{assignmentId}/verify")
    public ResponseEntity<JournalVerifyResponse> verifyDay(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable("assignmentId") UUID assignmentId,
            @RequestParam("date") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate journalDate) {
        return ResponseEntity.ok(journalService.verifyArchivedDay(actor, assignmentId, journalDate));
    }

    @GetMapping("/missing")
    public ResponseEntity<List<MissingJournalRow>> listMissing(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestParam(name = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(name = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok(journalService.listMissingJournalsForExport(actor, from, to));
    }
}
