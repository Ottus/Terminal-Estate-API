package com.bank.pos.remote.internal;

import com.bank.pos.auth.AuthPublicApi;
import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.estate.EstatePublicApi;
import com.bank.pos.estate.EstatePublicApi.TerminalAssignmentView;
import com.bank.pos.remote.RemoteAgentPort;
import com.bank.pos.shared.DomainExceptions.ResourceForbiddenException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/remote")
public class RemoteController {

    private final EstatePublicApi estatePublicApi;
    private final AuthPublicApi authPublicApi;
    private final RemoteAgentPort remoteAgentPort;

    public RemoteController(
            EstatePublicApi estatePublicApi,
            AuthPublicApi authPublicApi,
            RemoteAgentPort remoteAgentPort) {
        this.estatePublicApi = estatePublicApi;
        this.authPublicApi = authPublicApi;
        this.remoteAgentPort = remoteAgentPort;
    }

    @PostMapping("/terminals/{assignmentId}/actions")
    public ResponseEntity<Void> requestRemoteAction(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable("assignmentId") UUID assignmentId,
            @Valid @RequestBody RemoteActionRequest request) {
        TerminalAssignmentView assignment = estatePublicApi.findAssignmentById(assignmentId)
                .orElseThrow(() -> new ResourceForbiddenException("Access denied"));
        authPublicApi.requireBranchAccess(actor, assignment.branchCode(), assignment.regionCode());

        remoteAgentPort.executeAction(assignmentId, actor.userId(), request.action(), request.reason());
        return ResponseEntity.status(501).build();
    }

    public record RemoteActionRequest(
            @NotBlank @Size(max = 40) String action,
            @Size(max = 255) String reason) {
    }
}
