package com.bank.pos.telemetry.internal;

import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.telemetry.TerminalHealthEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Branch/region-scoped Server-Sent Events hub.
 * Events are fanned out strictly after DB commit and only to subscribers authorized for that scope.
 */
@Component
public class TelemetrySseHub {

    private static final long EMITTER_TIMEOUT_MS = 180_000L;
    private final List<ScopedEmitter> emitters = new CopyOnWriteArrayList<>();

    public SseEmitter register(AuthenticatedActor actor) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        ScopedEmitter entry = new ScopedEmitter(actor, emitter);
        emitters.add(entry);
        emitter.onCompletion(() -> emitters.remove(entry));
        emitter.onTimeout(() -> emitters.remove(entry));
        emitter.onError(ex -> emitters.remove(entry));
        try {
            emitter.send(SseEmitter.event().name("connected").data("{\"status\":\"ok\"}"));
        } catch (IOException ex) {
            emitters.remove(entry);
        }
        return emitter;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTerminalHealth(TerminalHealthEvent event) {
        for (ScopedEmitter entry : emitters) {
            if (!canSee(entry.actor(), event.branchCode(), event.regionCode())) {
                continue;
            }
            try {
                entry.emitter().send(SseEmitter.event().name("terminal-health").data(event));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(entry);
            }
        }
    }

    @Scheduled(fixedRate = 25_000L)
    public void heartbeat() {
        for (ScopedEmitter entry : emitters) {
            try {
                entry.emitter().send(SseEmitter.event().comment("keepalive"));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(entry);
            }
        }
    }

    public int activeSubscribers() {
        return emitters.size();
    }

    static boolean canSee(AuthenticatedActor actor, String branchCode, String regionCode) {
        if (actor == null) {
            return false;
        }
        return switch (actor.role()) {
            case ADMIN, COMPLIANCE_AUDITOR -> true;
            case REGIONAL_OPS -> actor.regionCode() != null && actor.regionCode().equals(regionCode);
            case BRANCH_OPS -> actor.branchCode() != null && actor.branchCode().equals(branchCode);
        };
    }

    private record ScopedEmitter(AuthenticatedActor actor, SseEmitter emitter) {
    }
}
