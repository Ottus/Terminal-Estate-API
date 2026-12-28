package com.bank.pos.estate.internal;

import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.estate.EstatePublicApi.EstateOverviewResponse;
import com.bank.pos.estate.EstatePublicApi.PagedResponse;
import com.bank.pos.estate.EstatePublicApi.TerminalDetailDto;
import com.bank.pos.estate.EstatePublicApi.TerminalSummaryDto;
import com.bank.pos.estate.internal.EstateService.SwapTerminalRequest;
import com.bank.pos.shared.DomainExceptions.BadRequestException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/estate")
public class EstateController {

    private final EstateService estateService;

    public EstateController(EstateService estateService) {
        this.estateService = estateService;
    }

    @GetMapping("/overview")
    public ResponseEntity<EstateOverviewResponse> getOverview(
            @AuthenticationPrincipal AuthenticatedActor actor) {
        return ResponseEntity.ok(estateService.getOverview(actor));
    }

    @GetMapping("/terminals")
    public ResponseEntity<PagedResponse<TerminalSummaryDto>> listTerminals(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestParam(name = "connectivityState", required = false) String connectivityState,
            @RequestParam(name = "geoComplianceState", required = false) String geoComplianceState,
            @RequestParam(name = "ptsaHealth", required = false) String ptsaHealth,
            @RequestParam(name = "ptspCode", required = false) String ptspCode,
            @RequestParam(name = "includeHistorical", defaultValue = "false") boolean includeHistorical,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "25") int size) {
        return ResponseEntity.ok(estateService.listTerminals(
                actor, connectivityState, geoComplianceState, ptsaHealth, ptspCode, includeHistorical, page, size));
    }

    @GetMapping("/terminals/{assignmentId}")
    public ResponseEntity<TerminalDetailDto> getTerminalDetail(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable("assignmentId") UUID assignmentId) {
        return ResponseEntity.ok(estateService.getTerminalDetail(actor, assignmentId));
    }

    @PostMapping("/swaps")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<TerminalDetailDto> swapTerminal(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody SwapBody body) {
        if (body.newSerialNumber().isBlank()) {
            throw new BadRequestException("newSerialNumber is required");
        }
        TerminalDetailDto dto = estateService.swapTerminal(
                actor,
                new SwapTerminalRequest(
                        body.currentAssignmentId(),
                        body.newSerialNumber(),
                        body.oem(),
                        body.model(),
                        body.ptspCode(),
                        body.swapTime()));
        return ResponseEntity.status(HttpStatus.CREATED).body(dto);
    }

    public record SwapBody(
            @NotNull UUID currentAssignmentId,
            @NotBlank @Size(max = 64) String newSerialNumber,
            @NotBlank @Size(max = 40) String oem,
            @NotBlank @Size(max = 60) String model,
            @Size(max = 32) String ptspCode,
            Instant swapTime) {
    }
}
