package com.bank.pos.auth.internal;

import com.bank.pos.auth.Role;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "app_users", schema = "auth")
public class AppUserEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "email", nullable = false, unique = true, length = 255)
    private String email;

    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 30)
    private Role role;

    @Column(name = "branch_code", length = 32)
    private String branchCode;

    @Column(name = "region_code", length = 32)
    private String regionCode;

    @Column(name = "token_version", nullable = false)
    private long tokenVersion;

    @Column(name = "tokens_valid_after")
    private Instant tokensValidAfter;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected AppUserEntity() {
    }

    public AppUserEntity(
            UUID id,
            String email,
            String passwordHash,
            Role role,
            String branchCode,
            String regionCode,
            Instant createdAt) {
        this.id = id;
        this.email = email;
        this.passwordHash = passwordHash;
        this.role = role;
        this.branchCode = branchCode;
        this.regionCode = regionCode;
        this.tokenVersion = 0L;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Role getRole() {
        return role;
    }

    public String getBranchCode() {
        return branchCode;
    }

    public String getRegionCode() {
        return regionCode;
    }

    public long getTokenVersion() {
        return tokenVersion;
    }

    public Instant getTokensValidAfter() {
        return tokensValidAfter;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
