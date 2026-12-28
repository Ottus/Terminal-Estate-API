package com.bank.pos.audit;

public interface AuditPublicApi {

    void appendAuditEvent(String shardKey, String actorId, String action, String payloadJson);

    boolean verifyChain(String shardKey);

    String sanitizeCsvCell(String raw);
}
