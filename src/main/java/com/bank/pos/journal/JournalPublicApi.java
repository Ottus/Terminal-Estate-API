package com.bank.pos.journal;

import com.bank.pos.auth.AuthenticatedActor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public interface JournalPublicApi {

    List<MissingJournalRow> listMissingJournalsForExport(AuthenticatedActor actor, LocalDate fromDate, LocalDate toDate);

    List<ArchiveManifestDto> listManifestsForExport(AuthenticatedActor actor, LocalDate fromDate, LocalDate toDate);

    record MissingJournalRow(
            UUID assignmentId,
            LocalDate journalDate,
            String ptspCode,
            String branchCode,
            String regionCode,
            String status,
            Integer declaredCount,
            int ingestedCount,
            Instant cutoffAt) {
    }

    record ArchiveManifestDto(
            UUID id,
            UUID assignmentId,
            LocalDate journalDate,
            int manifestVersion,
            String prevDigest,
            int entryCount,
            BigDecimal approvedTotal,
            BigDecimal unsuccessfulTotal,
            String sha256Digest,
            String archivedBy,
            Instant archivedAt) {
    }
}
