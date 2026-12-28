package com.bank.pos.telemetry.internal;

import com.bank.pos.estate.EstatePublicApi;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Periodically transitions stale ACTIVE/OFFLINE/DORMANT terminals per DESIGN.md Section 5.5.
 */
@Component
@Profile("!test")
public class TerminalFreshnessJob {

    private final EstatePublicApi estatePublicApi;

    public TerminalFreshnessJob(EstatePublicApi estatePublicApi) {
        this.estatePublicApi = estatePublicApi;
    }

    @Scheduled(fixedDelayString = "${app.telemetry.freshness-sweep-ms:60000}")
    public void sweep() {
        estatePublicApi.refreshStaleConnectivityStates(Instant.now());
    }
}
