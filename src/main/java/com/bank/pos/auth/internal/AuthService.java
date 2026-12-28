package com.bank.pos.auth.internal;

import com.bank.pos.auth.AuthPublicApi;
import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.auth.Role;
import com.bank.pos.auth.internal.AuthDtos.LoginRequest;
import com.bank.pos.auth.internal.AuthDtos.RegisterRequest;
import com.bank.pos.auth.internal.AuthDtos.RegisterResponse;
import com.bank.pos.auth.internal.AuthDtos.TokenResponse;
import com.bank.pos.shared.DomainExceptions.ConflictException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService implements AuthPublicApi {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private final AppUserRepository appUserRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;
    private final TransactionTemplate requiresNewTx;
    private final String dummyBcryptHash;

    public AuthService(
            AppUserRepository appUserRepository,
            RefreshTokenRepository refreshTokenRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            JwtProperties jwtProperties,
            PlatformTransactionManager transactionManager) {
        this.appUserRepository = appUserRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.jwtProperties = jwtProperties;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.dummyBcryptHash = passwordEncoder.encode("dummy-constant-time-pos-secret-2026");
    }

    @Transactional
    public RegisterResponse register(RegisterRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        if (appUserRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new ConflictException("Email is already registered");
        }
        String branchCode = request.branchCode().trim().toUpperCase(Locale.ROOT);
        String regionCode = (request.regionCode() == null || request.regionCode().isBlank())
                ? null
                : request.regionCode().trim().toUpperCase(Locale.ROOT);

        // Self-registration is strictly pinned to least-privilege BRANCH_OPS (never client-supplied role).
        AppUserEntity entity = new AppUserEntity(
                UUID.randomUUID(),
                normalizedEmail,
                passwordEncoder.encode(request.password()),
                Role.BRANCH_OPS,
                branchCode,
                regionCode,
                Instant.now());

        try {
            appUserRepository.saveAndFlush(entity);
        } catch (DataIntegrityViolationException ex) {
            throw new ConflictException("Email is already registered");
        }

        return new RegisterResponse(
                entity.getId(),
                entity.getEmail(),
                entity.getRole(),
                entity.getBranchCode(),
                entity.getRegionCode());
    }

    @Transactional
    public TokenResponse login(LoginRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        AppUserEntity user = appUserRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);
        if (user == null) {
            passwordEncoder.matches(request.password(), dummyBcryptHash);
            throw new BadCredentialsException("Invalid credentials");
        }
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new BadCredentialsException("Invalid credentials");
        }

        UUID sessionId = UUID.randomUUID();
        String accessToken = jwtService.issueAccessToken(user, sessionId);
        String rawRefresh = generateOpaqueToken();
        Instant now = Instant.now();

        refreshTokenRepository.save(new RefreshTokenEntity(
                UUID.randomUUID(),
                user.getId(),
                sessionId,
                sha256Hex(rawRefresh),
                null,
                now.plusSeconds(jwtProperties.getRefreshTtlSeconds()),
                now));

        return new TokenResponse(
                accessToken, rawRefresh, "Bearer", jwtProperties.getAccessTtlSeconds(),
                user.getId(), user.getRole(), user.getBranchCode(), user.getRegionCode());
    }

    @Transactional
    public TokenResponse refresh(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new BadCredentialsException("Missing refresh token");
        }
        RefreshTokenEntity existing = refreshTokenRepository.findByTokenHash(sha256Hex(rawRefreshToken.trim()))
                .orElseThrow(() -> new BadCredentialsException("Invalid refresh token"));

        Instant now = Instant.now();
        if (existing.getRevokedAt() != null) {
            requiresNewTx.executeWithoutResult(status ->
                    refreshTokenRepository.revokeFamily(existing.getFamilyId(), now));
            throw new BadCredentialsException("Refresh token reuse detected");
        }
        if (!existing.getExpiresAt().isAfter(now)) {
            throw new BadCredentialsException("Refresh token expired");
        }

        int rotated = refreshTokenRepository.markRotatedIfActive(existing.getId(), now);
        if (rotated == 0) {
            requiresNewTx.executeWithoutResult(status ->
                    refreshTokenRepository.revokeFamily(existing.getFamilyId(), now));
            throw new BadCredentialsException("Refresh token reuse detected");
        }

        AppUserEntity user = appUserRepository.findById(existing.getUserId())
                .orElseThrow(() -> new BadCredentialsException("User not found"));

        String nextRefresh = generateOpaqueToken();
        refreshTokenRepository.save(new RefreshTokenEntity(
                UUID.randomUUID(),
                user.getId(),
                existing.getFamilyId(),
                sha256Hex(nextRefresh),
                existing.getId(),
                now.plusSeconds(jwtProperties.getRefreshTtlSeconds()),
                now));

        return new TokenResponse(
                jwtService.issueAccessToken(user, existing.getFamilyId()),
                nextRefresh,
                "Bearer",
                jwtProperties.getAccessTtlSeconds(),
                user.getId(),
                user.getRole(),
                user.getBranchCode(),
                user.getRegionCode());
    }

    @Transactional
    public void logoutAll(UUID userId) {
        Instant now = Instant.now();
        appUserRepository.incrementTokenVersionAndSetValidAfter(userId, now);
        refreshTokenRepository.revokeAllByUserId(userId, now);
    }

    @Override
    public void requireBranchAccess(AuthenticatedActor actor, String targetBranchCode, String targetRegionCode) {
        AuthPublicApi.checkBranchScope(actor, targetBranchCode, targetRegionCode);
    }

    private static String generateOpaqueToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
