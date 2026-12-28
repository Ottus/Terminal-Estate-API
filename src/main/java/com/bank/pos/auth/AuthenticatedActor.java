package com.bank.pos.auth;

import java.util.UUID;

public record AuthenticatedActor(
        UUID userId,
        String email,
        Role role,
        String branchCode,
        String regionCode,
        UUID sessionId) {
}
