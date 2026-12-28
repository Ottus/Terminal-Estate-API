package com.bank.pos.remote;

import java.util.UUID;

/**
 * Port boundary for certified OEM/PTSP remote terminal operations.
 * v1 binds MockedOemAgentAdapter (501 PENDING_OEM_SDK); live hardware control
 * requires OEM-signed agents, PTSP deployment pipelines, RKI keys, and maker-checker approval.
 */
public interface RemoteAgentPort {

    void executeAction(UUID assignmentId, UUID actorId, String action, String reason);
}
