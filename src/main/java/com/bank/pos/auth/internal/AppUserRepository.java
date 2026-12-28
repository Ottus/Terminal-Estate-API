package com.bank.pos.auth.internal;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface AppUserRepository extends JpaRepository<AppUserEntity, UUID> {

    boolean existsByEmailIgnoreCase(String email);

    Optional<AppUserEntity> findByEmailIgnoreCase(String email);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AppUserEntity u SET u.tokenVersion = u.tokenVersion + 1, u.tokensValidAfter = :now WHERE u.id = :id")
    int incrementTokenVersionAndSetValidAfter(@Param("id") UUID id, @Param("now") Instant now);
}
