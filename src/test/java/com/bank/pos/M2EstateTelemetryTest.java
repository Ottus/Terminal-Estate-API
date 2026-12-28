package com.bank.pos;

import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.auth.Role;
import com.bank.pos.estate.EstatePublicApi;
import com.bank.pos.telemetry.internal.TelemetryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class M2EstateTelemetryTest extends IntegrationTestSupport {

    private static final String INGEST_KEY = TelemetryService.DEFAULT_DEV_INGEST_KEY;
    private static final String IKEJA_ASSIGNMENT = "33333333-3333-4333-8333-333333333001";
    private static final String VI_ASSIGNMENT = "33333333-3333-4333-8333-333333333005";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private EstatePublicApi estatePublicApi;

    @Test
    void rejectsMissingOrInvalidTerminalKeyAndEnforcesDeduplicationSkewAndOutOfOrder() throws Exception {
        Instant t1 = Instant.now().minusSeconds(10).truncatedTo(ChronoUnit.SECONDS);
        String body = telemetryJson("evt-dedup-1", "SN-PAX-0001", t1, "6.601838", "3.351486", "8.00", true, true);

        mockMvc.perform(post("/api/v1/telemetry").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", "wrong-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());

        // First accepted, second deduplicated
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deduplicated").value(false));

        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deduplicated").value(true));

        Integer stored = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM telemetry.telemetry_events WHERE serial_number = 'SN-PAX-0001' AND event_id = 'evt-dedup-1'",
                Integer.class);
        assertThat(stored).isEqualTo(1);

        // Future clock skew (> 5 min) quarantined
        String skewBody = telemetryJson("evt-skew-1", "SN-PAX-0001", Instant.now().plus(20, ChronoUnit.MINUTES),
                "6.603500", "3.353500", "5.00", false, false);
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(skewBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clockSkewFlagged").value(true));

        // Out-of-order older ping does not overwrite fresher state
        String olderBody = telemetryJson("evt-ooo-1", "SN-PAX-0001", t1.minusSeconds(600),
                "6.605000", "3.355000", "5.00", false, false);
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(olderBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outOfOrder").value(true))
                .andExpect(jsonPath("$.ptsaHealth").value("DUAL_UP"));
    }

    @Test
    void enforces70mGeofenceHysteresisLowAccuracyAndOrthogonalPtsaState() throws Exception {
        // Use SN-PAX-0003-NEW (merchant anchored at 6.601838, 3.351486)
        Instant base = Instant.now().minusSeconds(60);

        // 1. Low-accuracy ping far away (> 50 m accuracy) -> LOW_ACCURACY, NOT breach
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(telemetryJson("hyst-1", "SN-PAX-0003-NEW", base.plusSeconds(1),
                                "6.603000", "3.351486", "90.00", true, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geoComplianceState").value("LOW_ACCURACY"));

        // 2. First accurate ping ~89 m away (6.602640, 3.351486) -> PENDING_BREACH (no flap)
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(telemetryJson("hyst-2", "SN-PAX-0003-NEW", base.plusSeconds(2),
                                "6.602640", "3.351486", "10.00", true, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geoComplianceState").value("PENDING_BREACH"));

        // 3. Second accurate ping ~89 m away + NIBSS down -> GEO_BREACH AND NIBSS_DEGRADED orthogonally
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(telemetryJson("hyst-3", "SN-PAX-0003-NEW", base.plusSeconds(3),
                                "6.602640", "3.351486", "10.00", false, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geoComplianceState").value("GEO_BREACH"))
                .andExpect(jsonPath("$.ptsaHealth").value("NIBSS_DEGRADED"));

        // 4. Single ping inside hysteresis band (~62 m: 6.602395, 3.351486) -> holds GEO_BREACH
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(telemetryJson("hyst-4", "SN-PAX-0003-NEW", base.plusSeconds(4),
                                "6.602395", "3.351486", "10.00", true, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geoComplianceState").value("GEO_BREACH"))
                .andExpect(jsonPath("$.ptsaHealth").value("DUAL_UP"));

        // 5. One ping <= 55 m (~15 m) -> still GEO_BREACH (needs 2 consecutive inside)
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(telemetryJson("hyst-5", "SN-PAX-0003-NEW", base.plusSeconds(5),
                                "6.601970", "3.351486", "10.00", true, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geoComplianceState").value("GEO_BREACH"));

        // 6. Second ping <= 55 m -> clears cleanly to COMPLIANT
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(telemetryJson("hyst-6", "SN-PAX-0003-NEW", base.plusSeconds(6),
                                "6.601970", "3.351486", "10.00", true, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geoComplianceState").value("COMPLIANT"));

        // 7. Single ping > 250 m (~350 m) -> instant GEO_BREACH
        mockMvc.perform(post("/api/v1/telemetry")
                        .header("X-Terminal-Key", INGEST_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(telemetryJson("hyst-7", "SN-PAX-0003-NEW", base.plusSeconds(7),
                                "6.605000", "3.351486", "10.00", true, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.geoComplianceState").value("GEO_BREACH"));
    }

    @Test
    void enforcesBranchScopeBolaAntiEnumerationAndUnauthSseBlock() throws Exception {
        String ikejaToken = registerAndLogin("ikeja-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", null);
        String regionalToken = registerAndLogin("reg-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", "REGIONAL_OPS");
        String adminToken = registerAndLogin("adm-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", "ADMIN");

        // Unauthenticated SSE stream rejected
        mockMvc.perform(get("/api/v1/telemetry/stream")).andExpect(status().isUnauthorized());

        // Ikeja BRANCH_OPS sees only Ikeja active assignments (3: 3001, 3002, 3004)
        MvcResult ikejaList = mockMvc.perform(get("/api/v1/estate/terminals")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ikejaToken))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(jsonMapper.readTree(ikejaList.getResponse().getContentAsString()).get("totalItems").asLong())
                .isEqualTo(3L);

        // Cross-branch (VI) and non-existent IDs both return 403 Forbidden (anti-enumeration)
        mockMvc.perform(get("/api/v1/estate/terminals/" + IKEJA_ASSIGNMENT)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ikejaToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/estate/terminals/" + VI_ASSIGNMENT)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ikejaToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/estate/terminals/" + UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + ikejaToken))
                .andExpect(status().isForbidden());

        // REGIONAL_OPS (SW) sees Ikeja + VI (5 active), ADMIN sees all 9 active assignments
        MvcResult regOverview = mockMvc.perform(get("/api/v1/estate/overview")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + regionalToken))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(jsonMapper.readTree(regOverview.getResponse().getContentAsString()).get("totalActiveAssignments").asLong())
                .isEqualTo(5L);

        MvcResult adminOverview = mockMvc.perform(get("/api/v1/estate/overview")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(jsonMapper.readTree(adminOverview.getResponse().getContentAsString()).get("totalActiveAssignments").asLong())
                .isEqualTo(9L);

        // Verify SSE scope helper directly
        AuthenticatedActor branchActor = new AuthenticatedActor(
                UUID.randomUUID(), "a@b.ng", Role.BRANCH_OPS, "LAG-IKEJA-01", "SW", UUID.randomUUID());
        assertThat(com.bank.pos.telemetry.internal.TelemetrySseHubTestAccessor.canSee(branchActor, "LAG-IKEJA-01", "SW")).isTrue();
        assertThat(com.bank.pos.telemetry.internal.TelemetrySseHubTestAccessor.canSee(branchActor, "LAG-VI-02", "SW")).isFalse();
    }

    @Test
    void hardwareSwapPreservesTidHistoryAndRejectsPostSwapOldSerial() throws Exception {
        String branchToken = registerAndLogin("swap-br-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", null);
        String adminToken = registerAndLogin("swap-adm-" + UUID.randomUUID() + "@bank.ng", "LAG-IKEJA-01", "SW", "ADMIN");

        // Create a dedicated test terminal so other tests using SN-PAX-0001 remain isolated
        UUID termId = UUID.randomUUID();
        UUID assignId = UUID.randomUUID();
        Instant validFrom = Instant.now().minus(10, ChronoUnit.DAYS);
        String oldSerial = "SN-SWAP-OLD-" + UUID.randomUUID().toString().substring(0, 6);
        String newSerial = "SN-SWAP-NEW-" + UUID.randomUUID().toString().substring(0, 6);
        String tid = String.valueOf(20900000 + (int) (Math.abs(termId.getLeastSignificantBits()) % 90000));

        jdbcTemplate.update(
                "INSERT INTO estate.terminals (id, serial_number, oem, model, ptsp_code) VALUES (?, ?, 'PAX', 'A910', 'PTSP-ALPHA')",
                termId, oldSerial);
        jdbcTemplate.update(
                "INSERT INTO estate.terminal_assignments (id, terminal_id, tid, merchant_id, valid_from) VALUES (?, ?, ?, '11111111-1111-4111-8111-111111111001', ?)",
                assignId, termId, tid, Timestamp.from(validFrom));
        jdbcTemplate.update(
                "INSERT INTO estate.terminal_state (terminal_assignment_id, connectivity_state, geo_compliance_state, ptsa_health, nibss_up, upsl_up) VALUES (?, 'ACTIVE', 'COMPLIANT', 'DUAL_UP', TRUE, TRUE)",
                assignId);

        Instant swapTime = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        String swapBody = """
                {"currentAssignmentId":"%s","newSerialNumber":"%s","oem":"PAX","model":"A920 Pro","swapTime":"%s"}
                """.formatted(assignId, newSerial, swapTime);

        UUID newAssignId = null;
        UUID staleAssignId = null;
        UUID staleId = null;
        try {
            // BRANCH_OPS cannot swap
            mockMvc.perform(post("/api/v1/estate/swaps")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + branchToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(swapBody))
                    .andExpect(status().isForbidden());

            // ADMIN swaps cleanly -> history contains 2 entries sharing the same TID
            MvcResult swapRes = mockMvc.perform(post("/api/v1/estate/swaps")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(swapBody))
                    .andExpect(status().isCreated())
                    .andReturn();
            JsonNode swapJson = jsonMapper.readTree(swapRes.getResponse().getContentAsString());
            newAssignId = UUID.fromString(swapJson.get("assignmentId").asText());
            assertThat(swapJson.get("tid").asText()).isEqualTo(tid);
            assertThat(swapJson.get("tidHistory")).hasSize(2);

            // Post-swap ping from OLD serial is rejected (403); pre-swap ping resolves to old assignment
            mockMvc.perform(post("/api/v1/telemetry")
                            .header("X-Terminal-Key", INGEST_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(telemetryJson("old-after", oldSerial, swapTime.plusSeconds(60),
                                    "6.601838", "3.351486", "8.00", true, true)))
                    .andExpect(status().isForbidden());

            mockMvc.perform(post("/api/v1/telemetry")
                            .header("X-Terminal-Key", INGEST_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(telemetryJson("old-before", oldSerial, swapTime.minusSeconds(60),
                                    "6.601838", "3.351486", "8.00", true, true)))
                    .andExpect(status().isOk());

            // Freshness sweep marks stale active terminal OFFLINE
            staleId = UUID.randomUUID();
            staleAssignId = UUID.randomUUID();
            String staleTid = String.valueOf(20800000 + (int) (Math.abs(staleId.getLeastSignificantBits()) % 90000));
            jdbcTemplate.update(
                    "INSERT INTO estate.terminals (id, serial_number, oem, model, ptsp_code) VALUES (?, ?, 'PAX', 'A920', 'PTSP-ALPHA')",
                    staleId, "SN-STALE-" + staleId.toString().substring(0, 6));
            jdbcTemplate.update(
                    "INSERT INTO estate.terminal_assignments (id, terminal_id, tid, merchant_id, valid_from) VALUES (?, ?, ?, '11111111-1111-4111-8111-111111111001', now() - interval '10 days')",
                    staleAssignId, staleId, staleTid);
            jdbcTemplate.update(
                    "INSERT INTO estate.terminal_state (terminal_assignment_id, connectivity_state, geo_compliance_state, ptsa_health, nibss_up, upsl_up, last_event_time) VALUES (?, 'ACTIVE', 'COMPLIANT', 'DUAL_UP', TRUE, TRUE, now() - interval '2 hours')",
                    staleAssignId);

            estatePublicApi.refreshStaleConnectivityStates(Instant.now());
            String connAfter = jdbcTemplate.queryForObject(
                    "SELECT connectivity_state FROM estate.terminal_state WHERE terminal_assignment_id = ?",
                    String.class, staleAssignId);
            assertThat(connAfter).isEqualTo("OFFLINE");
        } finally {
            // Keep seeded active-assignment counts deterministic regardless of test execution order
            jdbcTemplate.update(
                    "UPDATE estate.terminal_assignments SET valid_to = now() WHERE id = ? AND valid_to IS NULL",
                    assignId);
            if (newAssignId != null) {
                jdbcTemplate.update(
                        "UPDATE estate.terminal_assignments SET valid_to = now() WHERE id = ? AND valid_to IS NULL",
                        newAssignId);
            }
            if (staleAssignId != null) {
                jdbcTemplate.update(
                        "UPDATE estate.terminal_assignments SET valid_to = now() WHERE id = ? AND valid_to IS NULL",
                        staleAssignId);
            }
        }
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

    private static String telemetryJson(
            String eventId, String serial, Instant eventTime,
            String lat, String lon, String accuracy, boolean nibssUp, boolean upslUp) {
        return """
                {
                  "eventId": "%s",
                  "serialNumber": "%s",
                  "eventTime": "%s",
                  "lat": %s,
                  "lon": %s,
                  "gpsAccuracyM": %s,
                  "nibssUp": %s,
                  "upslUp": %s,
                  "batteryPct": 82
                }
                """.formatted(eventId, serial, eventTime.toString(), lat, lon, accuracy, nibssUp, upslUp);
    }
}
