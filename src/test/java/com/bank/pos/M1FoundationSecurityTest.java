package com.bank.pos;

import com.bank.pos.audit.AuditPublicApi;
import com.bank.pos.auth.AuthPublicApi;
import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.auth.Role;
import com.bank.pos.shared.DomainExceptions.ResourceForbiddenException;
import com.bank.pos.shared.GeoDistance;
import com.bank.pos.shared.PiiRedactor;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class M1FoundationSecurityTest extends IntegrationTestSupport {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AuditPublicApi auditPublicApi;

    @Autowired
    private DataSource primaryDataSource;

    @Autowired
    @Qualifier("batchDataSource")
    private DataSource batchDataSource;

    @Test
    void dualHikariPoolsAreConfiguredAndIsolated() {
        assertThat(primaryDataSource).isInstanceOf(HikariDataSource.class);
        assertThat(batchDataSource).isInstanceOf(HikariDataSource.class);
        assertThat(((HikariDataSource) primaryDataSource).getPoolName()).isEqualTo("pos-live-pool");
        assertThat(((HikariDataSource) batchDataSource).getPoolName()).isEqualTo("pos-batch-pool");
        assertThat(((HikariDataSource) batchDataSource).getMaximumPoolSize()).isEqualTo(4);
    }

    @Test
    void appRuntimeRoleHasZeroDdlAndZeroMutationOnAppendOnlyTables() throws SQLException {
        String jdbcUrl = ContainersConfig.POSTGRES.getJdbcUrl();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "app_runtime_role", "test_pos_runtime_secret_123");
             Statement stmt = conn.createStatement()) {
            assertThatThrownBy(() -> stmt.execute("CREATE TABLE journal.illegal_table (id INT)"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> stmt.executeUpdate("UPDATE journal.journals_archive SET amount = 0"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> stmt.executeUpdate("DELETE FROM journal.journals_archive"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> stmt.executeUpdate("DELETE FROM audit.audit_logs"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> stmt.executeUpdate("DELETE FROM telemetry.telemetry_events"))
                    .isInstanceOf(SQLException.class);
            assertThat(stmt.executeQuery("SELECT COUNT(*) FROM estate.terminals").next()).isTrue();
        }
    }

    @Test
    void tidReassignmentExclusionConstraintPreventsOverlapAndSeedDiscrepancyMatches75kVs72k() {
        // Attempt overlapping assignment for TID 20330003 (already assigned from 2026-12-20 onward in V6)
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO estate.terminal_assignments (id, terminal_id, tid, merchant_id, valid_from, valid_to)
                VALUES (?, '22222222-2222-4222-8222-222222222001', '20330003',
                        '11111111-1111-4111-8111-111111111001', '2026-12-21 00:00:00+00', NULL)
                """, UUID.randomUUID()))
                .isInstanceOf(DataAccessException.class);

        BigDecimal approved = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM journal.journals_hot WHERE status = 'APPROVED'",
                BigDecimal.class);
        BigDecimal attempted = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM journal.journals_hot",
                BigDecimal.class);
        assertThat(approved).isEqualByComparingTo("72000.00");
        assertThat(attempted).isEqualByComparingTo("75000.00");
    }

    @Test
    void piiRedactorStripsPanTrack2CvvAndNinAndGeoDistanceMatches70mRule() {
        String dirty = "Card 4111 1111 1111 1111 ;4111111111111111=2712101? cvv=432 nin:12345678901 id=98765432109";
        String clean = PiiRedactor.redactText(dirty);
        assertThat(clean)
                .doesNotContain("4111 1111 1111 1111")
                .doesNotContain("4111111111111111=2712101")
                .doesNotContain("432")
                .doesNotContain("12345678901")
                .doesNotContain("98765432109")
                .contains("****1111")
                .contains("[REDACTED_TRACK2]")
                .contains("cvv=[REDACTED]")
                .contains("nin=[REDACTED]")
                .contains("[REDACTED_ID]");

        String tok1 = PiiRedactor.computeTxHmacToken("secret-a", "4111111111111111");
        String tok2 = PiiRedactor.computeTxHmacToken("secret-a", "4111111111111111");
        String tok3 = PiiRedactor.computeTxHmacToken("secret-b", "4111111111111111");
        assertThat(tok1).isEqualTo(tok2).isNotEqualTo(tok3).hasSize(64);

        BigDecimal breachMeters = GeoDistance.metersBetween(
                new BigDecimal("6.601838"), new BigDecimal("3.351486"),
                new BigDecimal("6.603100"), new BigDecimal("3.352400"));
        assertThat(breachMeters).isGreaterThan(GeoDistance.CBN_GEOFENCE_LIMIT_METERS);
    }

    @Test
    void authRejectsRoleInjectionRotatesRefreshRevokesFamilyOnReuseAndEnforcesBranchScope() throws Exception {
        String email = "ops-ikeja-" + UUID.randomUUID() + "@bank.ng";
        String password = "StrongPosPassword!2026";

        // Reject client-supplied role injection
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s","branchCode":"LAG-IKEJA-01","role":"ADMIN"}
                                """.formatted(email, password)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s","branchCode":"LAG-IKEJA-01","regionCode":"SW"}
                                """.formatted(email, password)))
                .andExpect(status().isCreated());

        MvcResult loginRes = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode loginJson = jsonMapper.readTree(loginRes.getResponse().getContentAsString());
        String accessToken = loginJson.get("accessToken").asText();
        String refresh1 = loginJson.get("refreshToken").asText();
        assertThat(loginJson.get("role").asText()).isEqualTo("BRANCH_OPS");

        // Authenticated /me succeeds; unknown route returns 404 (not 500)
        mockMvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/does-not-exist").header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken))
                .andExpect(status().isNotFound());

        // Rotate refresh token -> refresh2 succeeds, replaying refresh1 revokes entire family
        MvcResult rotRes = mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refresh1 + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String refresh2 = jsonMapper.readTree(rotRes.getResponse().getContentAsString()).get("refreshToken").asText();

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refresh1 + "\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"" + refresh2 + "\"}"))
                .andExpect(status().isUnauthorized());

        // Branch-scope BOLA guard check
        AuthenticatedActor branchActor = new AuthenticatedActor(
                UUID.randomUUID(), email, Role.BRANCH_OPS, "LAG-IKEJA-01", "SW", UUID.randomUUID());
        AuthPublicApi.checkBranchScope(branchActor, "LAG-IKEJA-01", "SW");
        assertThatThrownBy(() -> AuthPublicApi.checkBranchScope(branchActor, "LAG-VI-02", "SW"))
                .isInstanceOf(ResourceForbiddenException.class);
    }

    @Test
    void auditHashChainDetectsTampering() {
        String shard = "POS_M1_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        auditPublicApi.appendAuditEvent(shard, "ops-1", "TEST_A", "{\"k\":1}");
        auditPublicApi.appendAuditEvent(shard, "ops-2", "TEST_B", "{\"k\":2}");
        assertThat(auditPublicApi.verifyChain(shard)).isTrue();

        try {
            jdbcTemplate.execute("ALTER TABLE audit.audit_logs DISABLE TRIGGER trg_audit_logs_immutable");
            jdbcTemplate.update(
                    "UPDATE audit.audit_logs SET action = 'TAMPERED' WHERE shard_key = ? AND shard_seq = 1", shard);
        } finally {
            jdbcTemplate.execute("ALTER TABLE audit.audit_logs ENABLE TRIGGER trg_audit_logs_immutable");
        }
        assertThat(auditPublicApi.verifyChain(shard)).isFalse();
    }

    @Test
    void prodProfileFailsFastWithoutExternalKeys() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PosEstateApplication.class)
                .profiles("prod")
                .web(WebApplicationType.NONE)
                .properties(
                        "DB_URL=" + ContainersConfig.POSTGRES.getJdbcUrl(),
                        "DB_RUNTIME_USER=" + ContainersConfig.POSTGRES.getUsername(),
                        "DB_RUNTIME_PASSWORD=" + ContainersConfig.POSTGRES.getPassword())
                .run())
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("Production profile requires app.security.jwt.key-id");
    }
}
