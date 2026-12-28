package com.bank.pos.audit.internal;

import com.bank.pos.audit.AuditPublicApi;
import com.bank.pos.shared.DomainExceptions.BadRequestException;
import com.bank.pos.shared.PiiRedactor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class AuditChainService implements AuditPublicApi {

    private static final String GENESIS_HASH = "0".repeat(64);
    private static final HexFormat HEX = HexFormat.of();

    private final JdbcTemplate jdbcTemplate;

    public AuditChainService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRED)
    public void appendAuditEvent(String shardKey, String actorId, String action, String payloadJson) {
        String normalizedShard = requireBounded(shardKey, "shardKey", 32);
        String normalizedActor = requireBounded(actorId, "actorId", 64);
        String normalizedAction = requireBounded(action, "action", 80);
        String safePayload = PiiRedactor.redactText(payloadJson == null ? "" : payloadJson);

        jdbcTemplate.update("""
                INSERT INTO audit.audit_chain_heads (shard_key, last_shard_seq, last_hash)
                VALUES (?, 0, repeat('0', 64))
                ON CONFLICT (shard_key) DO NOTHING
                """, normalizedShard);

        ChainHead head = jdbcTemplate.queryForObject("""
                SELECT last_shard_seq, last_hash
                  FROM audit.audit_chain_heads
                 WHERE shard_key = ?
                   FOR UPDATE
                """,
                (rs, rowNum) -> new ChainHead(rs.getLong("last_shard_seq"), rs.getString("last_hash").trim()),
                normalizedShard);
        if (head == null) {
            throw new IllegalStateException("Missing audit chain head for shard " + normalizedShard);
        }

        long nextSeq = head.lastSeq() + 1L;
        Instant occurredAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String payloadHash = sha256Hex(safePayload);
        String entryHash = computeEntryHash(
                head.lastHash(), normalizedShard, nextSeq, normalizedActor, normalizedAction, payloadHash, occurredAt);

        jdbcTemplate.update("""
                INSERT INTO audit.audit_logs
                    (id, shard_key, shard_seq, prev_hash, entry_hash, actor_id, action, payload_hash, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                normalizedShard,
                nextSeq,
                head.lastHash(),
                entryHash,
                normalizedActor,
                normalizedAction,
                payloadHash,
                OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC));

        jdbcTemplate.update("""
                UPDATE audit.audit_chain_heads
                   SET last_shard_seq = ?, last_hash = ?
                 WHERE shard_key = ?
                """, nextSeq, entryHash, normalizedShard);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean verifyChain(String shardKey) {
        String normalizedShard = requireBounded(shardKey, "shardKey", 32);
        List<AuditRow> rows = jdbcTemplate.query("""
                SELECT shard_seq, prev_hash, entry_hash, actor_id, action, payload_hash, occurred_at
                  FROM audit.audit_logs
                 WHERE shard_key = ?
                 ORDER BY shard_seq ASC
                """, this::mapRow, normalizedShard);

        List<ChainHead> heads = jdbcTemplate.query("""
                SELECT last_shard_seq, last_hash
                  FROM audit.audit_chain_heads
                 WHERE shard_key = ?
                """,
                (rs, rowNum) -> new ChainHead(rs.getLong("last_shard_seq"), rs.getString("last_hash").trim()),
                normalizedShard);

        if (rows.isEmpty()) {
            return heads.isEmpty()
                    || (heads.getFirst().lastSeq() == 0L && constantTimeEquals(heads.getFirst().lastHash(), GENESIS_HASH));
        }
        if (heads.isEmpty()) {
            return false;
        }

        long expectedSeq = 1L;
        String expectedPrevHash = GENESIS_HASH;
        for (AuditRow row : rows) {
            if (row.shardSeq() != expectedSeq || !constantTimeEquals(row.prevHash(), expectedPrevHash)) {
                return false;
            }
            String expectedHash = computeEntryHash(
                    row.prevHash(), normalizedShard, row.shardSeq(),
                    row.actorId(), row.action(), row.payloadHash(), row.occurredAt());
            if (!constantTimeEquals(row.entryHash(), expectedHash)) {
                return false;
            }
            expectedPrevHash = row.entryHash();
            expectedSeq++;
        }

        ChainHead head = heads.getFirst();
        return head.lastSeq() == (expectedSeq - 1L) && constantTimeEquals(head.lastHash(), expectedPrevHash);
    }

    @Override
    public String sanitizeCsvCell(String raw) {
        if (raw == null) {
            return "";
        }
        String value = PiiRedactor.redactText(raw);
        if (!value.isEmpty()) {
            char first = value.charAt(0);
            String stripped = value.stripLeading();
            char firstNonWs = stripped.isEmpty() ? '\0' : stripped.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@'
                    || first == '\t' || first == '\r' || first == '\n'
                    || firstNonWs == '=' || firstNonWs == '+' || firstNonWs == '-' || firstNonWs == '@') {
                value = "'" + value;
            }
        }
        boolean needsQuotes = value.indexOf(',') >= 0 || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
        return needsQuotes ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }

    private AuditRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AuditRow(
                rs.getLong("shard_seq"),
                rs.getString("prev_hash").trim(),
                rs.getString("entry_hash").trim(),
                rs.getString("actor_id"),
                rs.getString("action"),
                rs.getString("payload_hash").trim(),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant().truncatedTo(ChronoUnit.MICROS));
    }

    public static String computeEntryHash(
            String prevHash,
            String shardKey,
            long shardSeq,
            String actorId,
            String action,
            String payloadHash,
            Instant occurredAt) {
        String ts = DateTimeFormatter.ISO_INSTANT.format(occurredAt.truncatedTo(ChronoUnit.MICROS));
        return sha256Hex(lp(prevHash) + lp(shardKey) + lp(Long.toString(shardSeq))
                + lp(actorId) + lp(action) + lp(payloadHash) + lp(ts));
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String lp(String s) {
        return s.length() + ":" + s + "|";
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String requireBounded(String value, String fieldName, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(fieldName + " must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new BadRequestException(fieldName + " exceeds max length " + maxLen);
        }
        return trimmed;
    }

    private record ChainHead(long lastSeq, String lastHash) {
    }

    private record AuditRow(
            long shardSeq, String prevHash, String entryHash,
            String actorId, String action, String payloadHash, Instant occurredAt) {
    }
}
