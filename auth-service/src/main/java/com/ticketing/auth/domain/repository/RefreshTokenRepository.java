package com.ticketing.auth.domain.repository;

import com.ticketing.auth.domain.model.RefreshToken;
import com.ticketing.auth.domain.model.RefreshToken.RevokeReason;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Every method that decides on or changes a token's state must run after
 * {@link UserRepository#lockById} in the same transaction. That lock is what
 * serialises refresh, logout and logout-all for one user; see AuthService.
 */
@Repository
public interface RefreshTokenRepository extends JpaRepository<RefreshToken, String> {

    /**
     * Owner of a token, without loading the token. Read before taking the user
     * lock, so it must not put the token into the persistence context: a token
     * loaded here would be served stale by every later query in the transaction.
     */
    @Query("SELECT rt.user.id FROM RefreshToken rt WHERE rt.tokenHash = :tokenHash")
    Optional<String> findUserIdByTokenHash(String tokenHash);

    /** SELECT ... FOR UPDATE: the row stays locked until the transaction ends. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT rt FROM RefreshToken rt WHERE rt.tokenHash = :tokenHash")
    Optional<RefreshToken> findByTokenHashForUpdate(String tokenHash);

    @Transactional(readOnly = true)
    @Query("SELECT rt FROM RefreshToken rt WHERE rt.user.id = :userId " +
           "AND rt.revoked = false AND rt.expiresAt > :now " +
           "ORDER BY rt.createdAt DESC")
    List<RefreshToken> findActiveByUserId(String userId, Instant now);

    @Transactional(readOnly = true)
    long countByUserIdAndRevokedFalse(String userId);

    /**
     * Revokes the still-valid tokens of one device session. Flushes pending
     * entity changes first and clears the persistence context after, so no
     * managed entity can later overwrite these rows with stale state.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("UPDATE RefreshToken rt SET rt.revoked = true, rt.revokedAt = :now, " +
           "rt.revokeReason = :reason " +
           "WHERE rt.familyId = :familyId AND rt.revoked = false")
    int revokeFamily(String familyId, RevokeReason reason, Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("UPDATE RefreshToken rt SET rt.revoked = true, rt.revokedAt = :now, " +
           "rt.revokeReason = :reason " +
           "WHERE rt.user.id = :userId AND rt.revoked = false")
    int revokeAllForUser(String userId, RevokeReason reason, Instant now);

    @Modifying
    @Transactional
    @Query("DELETE FROM RefreshToken rt WHERE rt.expiresAt < :cutoff")
    int deleteExpiredTokens(Instant cutoff);
}
