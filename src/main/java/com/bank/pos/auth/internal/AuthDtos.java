package com.bank.pos.auth.internal;

import com.bank.pos.auth.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public final class AuthDtos {

    private AuthDtos() {
    }

    public record RegisterRequest(
            @Email @NotBlank String email,
            @NotBlank @Size(min = 10, max = 128) String password,
            @NotBlank @Size(max = 32) String branchCode,
            @Size(max = 32) String regionCode) {
    }

    public record RegisterResponse(
            UUID userId,
            String email,
            Role role,
            String branchCode,
            String regionCode) {
    }

    public record LoginRequest(
            @Email @NotBlank String email,
            @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }

    public record TokenResponse(
            String accessToken,
            String refreshToken,
            String tokenType,
            long expiresIn,
            UUID userId,
            Role role,
            String branchCode,
            String regionCode) {
    }
}
