package com.bank.pos.telemetry.internal;

import com.bank.pos.auth.AuthenticatedActor;

public final class TelemetrySseHubTestAccessor {

    private TelemetrySseHubTestAccessor() {
    }

    public static boolean canSee(AuthenticatedActor actor, String branchCode, String regionCode) {
        return TelemetrySseHub.canSee(actor, branchCode, regionCode);
    }
}
