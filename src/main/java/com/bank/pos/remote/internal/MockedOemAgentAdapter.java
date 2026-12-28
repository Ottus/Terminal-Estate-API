package com.bank.pos.remote.internal;

import com.bank.pos.remote.RemoteAgentPort;
import com.bank.pos.shared.DomainExceptions.NotImplementedBoundaryException;
import com.bank.pos.shared.PiiRedactor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

@Component
public class MockedOemAgentAdapter implements RemoteAgentPort {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate requiresNewTx;

    public MockedOemAgentAdapter(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public void executeAction(UUID assignmentId, UUID actorId, String action, String reason) {
        String safeAction = truncate(PiiRedactor.sanitizeLog(action), 40);
        String safeReason = truncate(PiiRedactor.sanitizeLog(reason == null ? "" : reason), 255);

        requiresNewTx.executeWithoutResult(status -> jdbcTemplate.update("""
                INSERT INTO remote.remote_command_audit
                    (id, terminal_assignment_id, actor_id, requested_action, outcome, reason)
                VALUES (?, ?, ?, ?, 'PENDING_OEM_SDK', ?)
                """, UUID.randomUUID(), assignmentId, actorId, safeAction, safeReason));

        throw new NotImplementedBoundaryException(
                "Remote terminal action '" + safeAction
                        + "' is mocked (PENDING_OEM_SDK): requires OEM/PTSP-signed agent, RKI keys, and maker-checker approval.");
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
