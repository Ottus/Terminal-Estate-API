package com.bank.pos;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bank.pos.journal.internal.JournalService;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class M3JournalRemoteComplianceTest extends IntegrationTestSupport {

    private static final String POS3_NEW_ASSIGNMENT = "33333333-3333-4333-8333-333333333004";
    private static final String VI_ASSIGNMENT = "33333333-3333-4333-8333-333333333005";
    private static final String POS1_ASSIGNMENT = "33333333-3333-4333-8333-333333333001";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    @Qualifier("batchJdbcTemplate")
    private JdbcTemplate batchJdbcTemplate;

    @Autowired
    private PlatformTransactionManager primaryTransactionManager;

    @Autowired
    @Qualifier("batchTransactionManager")
    private PlatformTransactionManager batchTransactionManager;

    @Test
    void seededDiscrepancy75kVs72kIsVisibleAndBranchScoped() throws Exception {
        String ikejaToken = registerAndLogin("jrn-ikeja-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", null);
        String viToken = registerAndLogin("jrn-vi-" + UUID.randomUUID() + "@bank.ng", "LAG-VI-02", "SW", null);

        MvcResult res = mockMvc.perform(get("/api/v1/journals/terminals/" + POS3_NEW_ASSIGNMENT)
                        .param("date", "2026-12-27")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ikejaToken))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        assertThat(json.get("attemptedTotal").decimalValue()).isEqualByComparingTo("75000.00");
        assertThat(json.get("approvedTotal").decimalValue()).isEqualByComparingTo("72000.00");
        assertThat(json.get("unsuccessfulTotal").decimalValue()).isEqualByComparingTo("3000.00");
        assertThat(json.get("discrepancyAmount").decimalValue()).isEqualByComparingTo("3000.00");
        assertThat(json.get("entries")).hasSize(3);

        // Cross-branch BOLA denied with 403
        mockMvc.perform(get("/api/v1/journals/terminals/" + POS3_NEW_ASSIGNMENT)
                        .param("date", "2026-12-27")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void prePersistenceRedactionBlocksRawPanInDbAndLogsAndArchiveVerifyDetectsTamperingAndAddendum() throws Exception {
        String adminToken = registerAndLogin("jrn-adm-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", "ADMIN");
        LocalDate testDate = LocalDate.of(2026, 12, 24);
        String rawPan = "4111111111111111";

        Logger rootLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        rootLogger.addAppender(logAppender);

        try {
            String batchJson = """
                    {
                      "declaredCount": 2,
                      "entries": [
                        {
                          "serialNumber": "SN-PAX-0001",
                          "sourceEntryId": "REDACT-1",
                          "eventTime": "2026-12-24T10:00:00Z",
                          "txType": "PURCHASE",
                          "amount": 5000.00,
                          "currency": "NGN",
                          "status": "APPROVED",
                          "rrn": "6358100001",
                          "cardReference": "%s",
                          "summary": "Card %s track2=;%s=2712101? cvv=777 nin=12345678901"
                        },
                        {
                          "serialNumber": "SN-PAX-0001",
                          "sourceEntryId": "REDACT-2",
                          "eventTime": "2026-12-24T11:00:00Z",
                          "txType": "PURCHASE",
                          "amount": 1500.00,
                          "currency": "NGN",
                          "status": "DECLINED",
                          "rrn": "6358110002",
                          "cardReference": "%s",
                          "summary": "Insufficient funds"
                        }
                      ]
                    }
                    """.formatted(rawPan, rawPan, rawPan, rawPan);

            // Duplicate batch ingest is idempotent
            mockMvc.perform(post("/api/v1/journals/batch")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(batchJson))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.hotInserted").value(2));
            mockMvc.perform(post("/api/v1/journals/batch")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(batchJson))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.deduplicated").value(2));

            // Zero raw PAN / CVV / NIN in DB hot table or logs
            Integer panInHot = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM journal.journals_hot WHERE redacted_summary LIKE ? OR masked_card LIKE ?",
                    Integer.class, "%" + rawPan + "%", "%" + rawPan + "%");
            assertThat(panInHot).isEqualTo(0);

            String hmac1 = jdbcTemplate.queryForObject(
                    "SELECT tx_hmac_token FROM journal.journals_hot WHERE source_entry_id = 'REDACT-1'", String.class);
            String hmac2 = jdbcTemplate.queryForObject(
                    "SELECT tx_hmac_token FROM journal.journals_hot WHERE source_entry_id = 'REDACT-2'", String.class);
            assertThat(hmac1).isNotBlank().hasSize(64).isEqualTo(hmac2);

            boolean panLogged = logAppender.list.stream()
                    .anyMatch(ev -> ev.getFormattedMessage().contains(rawPan));
            assertThat(panLogged).isFalse();

            // Archive day concurrently with 2 threads (FOR UPDATE SKIP LOCKED -> exactly 1 manifest created)
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            List<Callable<Boolean>> tasks = List.of(
                    () -> archiveCall(adminToken, POS1_ASSIGNMENT, testDate, ready, start),
                    () -> archiveCall(adminToken, POS1_ASSIGNMENT, testDate, ready, start));
            int archivedWins = 0;
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                List<Future<Boolean>> futures = List.of(pool.submit(tasks.get(0)), pool.submit(tasks.get(1)));
                ready.await();
                start.countDown();
                for (Future<Boolean> f : futures) {
                    if (f.get()) {
                        archivedWins++;
                    }
                }
            }
            assertThat(archivedWins).isEqualTo(1);

            Integer hotRemaining = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM journal.journals_hot WHERE terminal_assignment_id = ? AND journal_date = ?",
                    Integer.class, UUID.fromString(POS1_ASSIGNMENT), Date.valueOf(testDate));
            assertThat(hotRemaining).isEqualTo(0);

            mockMvc.perform(get("/api/v1/journals/terminals/" + POS1_ASSIGNMENT + "/verify")
                            .param("date", testDate.toString())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.verified").value(true))
                    .andExpect(jsonPath("$.manifestCount").value(1));

            // Late-arrival addendum on an already-ARCHIVED day creates manifest v2 without mutating v1
            String lateBatch = """
                    {
                      "entries": [
                        {
                          "serialNumber": "SN-PAX-0001",
                          "sourceEntryId": "REDACT-LATE-3",
                          "eventTime": "2026-12-24T23:50:00Z",
                          "txType": "PURCHASE",
                          "amount": 2500.00,
                          "currency": "NGN",
                          "status": "APPROVED",
                          "rrn": "6358230003",
                          "cardReference": "%s",
                          "summary": "Late offline sync"
                        }
                      ]
                    }
                    """.formatted(rawPan);
            mockMvc.perform(post("/api/v1/journals/batch")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(lateBatch))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.lateAddendumManifests").value(1));

            mockMvc.perform(get("/api/v1/journals/terminals/" + POS1_ASSIGNMENT + "/verify")
                            .param("date", testDate.toString())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.verified").value(true))
                    .andExpect(jsonPath("$.manifestCount").value(2));

            // Simulate rogue DBA disabling trigger and modifying 1 Naira in archive -> /verify detects tamper
            try {
                jdbcTemplate.execute("ALTER TABLE journal.journals_archive DISABLE TRIGGER trg_journals_archive_immutable");
                jdbcTemplate.update(
                        "UPDATE journal.journals_archive SET amount = 5001.00 WHERE source_entry_id = 'REDACT-1'");
            } finally {
                jdbcTemplate.execute("ALTER TABLE journal.journals_archive ENABLE TRIGGER trg_journals_archive_immutable");
            }

            mockMvc.perform(get("/api/v1/journals/terminals/" + POS1_ASSIGNMENT + "/verify")
                            .param("date", testDate.toString())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.verified").value(false))
                    .andExpect(jsonPath("$.tampered").value(true));
        } finally {
            rootLogger.detachAppender(logAppender);
            logAppender.stop();
        }
    }

    @Test
    void batchBurstSmokeTestAndComplianceExportAndMockedRemote501() throws Exception {
        String auditorToken = registerAndLogin("aud-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", "COMPLIANCE_AUDITOR");
        String branchToken = registerAndLogin("br-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", null);
        String adminToken = registerAndLogin("rem-adm-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", "ADMIN");

        // 1,000-entry batch ingest smoke test through isolated pos-batch-pool
        List<JournalService.JournalEntryInput> entries = new ArrayList<>(1_000);
        Instant base = Instant.parse("2026-12-25T08:00:00Z");
        for (int i = 0; i < 1_000; i++) {
            entries.add(new JournalService.JournalEntryInput(
                    "SN-PAX-0001", "BURST-" + i, base.plusSeconds(i),
                    "PURCHASE", new BigDecimal("100.00"), "NGN", "APPROVED",
                    "RRN" + i, null, "Burst item " + i));
        }
        String payload = jsonMapper.writeValueAsString(new JournalService.BatchJournalRequest(1_000, entries));
        mockMvc.perform(post("/api/v1/journals/batch")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hotInserted").value(1000));

        // Compliance Export: BRANCH_OPS forbidden; AUDITOR receives safe CSV with nosniff
        mockMvc.perform(get("/api/v1/compliance/export")
                        .param("type", "GEO_BREACH")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + branchToken))
                .andExpect(status().isForbidden());

        MvcResult csvRes = mockMvc.perform(get("/api/v1/compliance/export")
                        .param("type", "MISSING_JOURNALS")
                        .param("format", "csv")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + auditorToken))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(csvRes.getResponse().getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(csvRes.getResponse().getContentAsString()).contains("PTSP-BETA").contains("MISSING");

        // Mocked RemoteAgentPort: cross-branch returns 403; ADMIN returns 501 PENDING_OEM_SDK + writes audit row
        mockMvc.perform(post("/api/v1/remote/terminals/" + VI_ASSIGNMENT + "/actions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + branchToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"DISABLE_TERMINAL\",\"reason\":\"Test\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/remote/terminals/" + POS1_ASSIGNMENT + "/actions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"DISABLE_TERMINAL\",\"reason\":\"Lost terminal report\"}"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.title").value("PENDING_OEM_SDK"));

        Integer remoteAudits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM remote.remote_command_audit WHERE outcome = 'PENDING_OEM_SDK'",
                Integer.class);
        assertThat(remoteAudits).isGreaterThanOrEqualTo(1);
    }

    @Test
    void dualTransactionManagersIsolateBatchRollbacksAndBulkLookupHonorsHalfOpenSwapWindows() throws Exception {
        // 1. Verify @Primary keeps JpaTransactionManager (for auth JPA) while batch pool has its own DataSourceTransactionManager
        assertThat(primaryTransactionManager).isInstanceOf(JpaTransactionManager.class);
        assertThat(batchTransactionManager).isInstanceOf(DataSourceTransactionManager.class);
        assertThat(batchTransactionManager).isNotSameAs(primaryTransactionManager);

        // 2. Verify batchJdbcTemplate participates in batchTransactionManager and rolls back atomically on failure
        String rollbackSourceId = "ROLLBACK-" + UUID.randomUUID().toString().substring(0, 8);
        TransactionTemplate batchTx = new TransactionTemplate(batchTransactionManager);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> batchTx.executeWithoutResult(status -> {
            batchJdbcTemplate.update("""
                    INSERT INTO journal.journals_hot (
                        id, terminal_assignment_id, serial_number, tid, branch_code, region_code,
                        journal_date, source_entry_id, event_time, received_at, tx_type, amount,
                        currency, status, rrn, tx_hmac_token, masked_card, redacted_summary, late_arrival
                    ) VALUES (?, ?, 'SN-PAX-0001', '20330001', 'LAG-IKEJA-01', 'SW',
                              '2026-12-23', ?, '2026-12-23 10:00:00+00', now(), 'PURCHASE', 100.00,
                              'NGN', 'APPROVED', 'RRNRB1', repeat('d', 64), '****4444', 'Rollback test', FALSE)
                    """, UUID.randomUUID(), UUID.fromString(POS1_ASSIGNMENT), rollbackSourceId);
            throw new IllegalStateException("Simulated downstream failure inside batch tx");
        })).isInstanceOf(IllegalStateException.class);

        Integer leakedRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal.journals_hot WHERE source_entry_id = ?",
                Integer.class, rollbackSourceId);
        assertThat(leakedRows).isEqualTo(0);

        // 3. Verify bulk lookup resolves closed SN-PAX-0003-OLD (< swapTime) AND SN-PAX-0003-NEW (== swapTime) in one batch
        String adminToken = registerAndLogin("swap-bulk-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", "ADMIN");
        String oldId = "SWAP-OLD-" + UUID.randomUUID().toString().substring(0, 6);
        String newId = "SWAP-NEW-" + UUID.randomUUID().toString().substring(0, 6);
        String mixedBatch = """
                {
                  "entries": [
                    {
                      "serialNumber": "SN-PAX-0003-OLD",
                      "sourceEntryId": "%s",
                      "eventTime": "2026-12-19T12:00:00Z",
                      "txType": "PURCHASE",
                      "amount": 1000.00,
                      "currency": "NGN",
                      "status": "APPROVED",
                      "rrn": "SWAP0001",
                      "cardReference": null,
                      "summary": "Pre-swap late journal"
                    },
                    {
                      "serialNumber": "SN-PAX-0003-NEW",
                      "sourceEntryId": "%s",
                      "eventTime": "2026-12-20T00:00:00Z",
                      "txType": "PURCHASE",
                      "amount": 2000.00,
                      "currency": "NGN",
                      "status": "APPROVED",
                      "rrn": "SWAP0002",
                      "cardReference": null,
                      "summary": "Exact swapTime boundary"
                    }
                  ]
                }
                """.formatted(oldId, newId);
        mockMvc.perform(post("/api/v1/journals/batch")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mixedBatch))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hotInserted").value(2));

        String oldAssigned = jdbcTemplate.queryForObject(
                "SELECT terminal_assignment_id::text FROM journal.journals_hot WHERE source_entry_id = ?",
                String.class, oldId);
        String newAssigned = jdbcTemplate.queryForObject(
                "SELECT terminal_assignment_id::text FROM journal.journals_hot WHERE source_entry_id = ?",
                String.class, newId);
        assertThat(oldAssigned).isEqualTo("33333333-3333-4333-8333-333333333003");
        assertThat(newAssigned).isEqualTo(POS3_NEW_ASSIGNMENT);

        // 4. Verify half-open [validFrom, validTo): SN-PAX-0003-OLD at exact swapTime (2026-12-20T00:00:00Z) is rejected (403)
        String boundaryReject = """
                {
                  "entries": [
                    {
                      "serialNumber": "SN-PAX-0003-OLD",
                      "sourceEntryId": "SWAP-EXACT-OLD",
                      "eventTime": "2026-12-20T00:00:00Z",
                      "txType": "PURCHASE",
                      "amount": 500.00,
                      "currency": "NGN",
                      "status": "APPROVED",
                      "rrn": "SWAP0003",
                      "cardReference": null,
                      "summary": "Must fail half-open end"
                    }
                  ]
                }
                """;
        mockMvc.perform(post("/api/v1/journals/batch")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(boundaryReject))
                .andExpect(status().isForbidden());
    }

    private boolean archiveCall(
            String token, String assignmentId, LocalDate date, CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        start.await();
        MvcResult res = mockMvc.perform(post("/api/v1/journals/terminals/" + assignmentId + "/archive")
                        .param("date", date.toString())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString()).get("archived").asBoolean();
    }

    private String registerAndLogin(String email, String branch, String region, String promoteRole) throws Exception {
        String password = "StrongPosPassword!2026";
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s","branchCode":"%s","regionCode":"%s"}
                                """.formatted(email, password, branch, region)))
                .andExpect(status().isCreated());
        if (promoteRole != null) {
            jdbcTemplate.update("UPDATE auth.app_users SET role = ? WHERE email = ?", promoteRole, email);
        }
        MvcResult loginRes = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper.readTree(loginRes.getResponse().getContentAsString()).get("accessToken").asText();
    }
}
