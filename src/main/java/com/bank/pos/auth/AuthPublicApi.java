package com.bank.pos.auth;

import com.bank.pos.shared.DomainExceptions.ResourceForbiddenException;

/**
 * Service-layer anti-enumeration BOLA guard enforcing branch/region scope BEFORE DB side effects.
 * Cross-scope and non-existent resources uniformly return 403 Forbidden.
 */
public interface AuthPublicApi {

    void requireBranchAccess(AuthenticatedActor actor, String targetBranchCode, String targetRegionCode);

    static void checkBranchScope(AuthenticatedActor actor, String targetBranchCode, String targetRegionCode) {
        if (actor == null || targetBranchCode == null || targetBranchCode.isBlank()) {
            throw new ResourceForbiddenException("Access denied");
        }
        boolean allowed = switch (actor.role()) {
            case ADMIN, COMPLIANCE_AUDITOR -> true;
            case REGIONAL_OPS -> actor.regionCode() != null && actor.regionCode().equals(targetRegionCode);
            case BRANCH_OPS -> actor.branchCode() != null && actor.branchCode().equals(targetBranchCode);
        };
        if (!allowed) {
            throw new ResourceForbiddenException("Access denied");
        }
    }
}
