package com.ticketing.auth.service;

import com.ticketing.auth.domain.model.RefreshToken;
import com.ticketing.auth.domain.model.RefreshToken.RevokeReason;
import com.ticketing.auth.domain.model.User;
import com.ticketing.auth.domain.repository.RefreshTokenRepository;
import com.ticketing.auth.domain.repository.UserRepository;
import com.ticketing.auth.dto.request.LoginRequest;
import com.ticketing.auth.dto.request.RegisterRequest;
import com.ticketing.auth.dto.response.AuthResponse;
import com.ticketing.auth.dto.response.UserResponse;
import com.ticketing.auth.exception.AuthException;
import com.ticketing.auth.kafka.SecurityEventProducer;
import com.ticketing.auth.security.JwtTokenService;
import com.ticketing.auth.security.LoginAttemptStore;
import com.ticketing.auth.security.RefreshGraceStore;
import com.ticketing.auth.security.TokenGenerationStore;
import com.ticketing.auth.security.TokenRevocationStore;
import com.ticketing.common.events.SecurityAlertEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private final UserRepository         userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final JwtTokenService        jwtTokenService;
    private final TokenRevocationStore   revocationStore;
    private final PasswordEncoder        passwordEncoder;
    private final TokenGenerationStore   tokenGenerations;
    private final SecurityEventProducer  securityEventProducer;
    private final RefreshGraceStore      graceStore;
    private final LoginAttemptStore      loginAttempts;

    // ── Register ──────────────────────────────────────────────────────────────

    @Transactional
    public UserResponse register(RegisterRequest request) {
        if (userRepository.existsByEmail(request.getEmail())) {
            throw AuthException.emailTaken();
        }
        if (userRepository.existsByUsername(request.getUsername())) {
            throw AuthException.usernameTaken();
        }

        User user = User.builder()
                .email(request.getEmail().toLowerCase().trim())
                .username(request.getUsername().trim())
                .passwordHash(passwordEncoder.encode(request.getPassword()))
                .role(User.Role.USER)
                .tenantId(request.getTenantId())
                .enabled(true)
                .emailVerified(false)
                .build();

        userRepository.save(user);
        log.info("User registered id={} email={}", user.getId(), user.getEmail());

        return toUserResponse(user);
    }

    // ── Login ─────────────────────────────────────────────────────────────────

    @Transactional
    public IssuedTokens login(LoginRequest request, String ipAddress, String deviceInfo) {
        // Find by email or username
        User user = userRepository.findByEmail(request.getEmailOrUsername())
                .or(() -> userRepository.findByUsername(request.getEmailOrUsername()))
                .orElseThrow(AuthException::invalidCredentials);

        if (!user.isEnabled()) {
            throw AuthException.accountDisabled();
        }
        // Counted first, checked second: see LoginAttemptStore.
        Duration wait = loginAttempts.take(user.getId(), ipAddress);
        if (!wait.isZero()) {
            log.warn("Login refused, too many wrong passwords userId={} ip={}", user.getId(), ipAddress);
            throw AuthException.accountLocked(wait.toSeconds() + 1);
        }
        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            throw AuthException.invalidCredentials();
        }
        loginAttempts.clear(user.getId(), ipAddress);

        // A login starts a new device session: a new family.
        Minted refresh = mintRefreshToken(user, UUID.randomUUID().toString(), ipAddress, deviceInfo);
        return issue(user, refresh.raw());
    }

    // ── Refresh ───────────────────────────────────────────────────────────────

    /**
     * Exchanges a refresh token for a new access token and, normally, a new
     * refresh token.
     *
     * <p><b>Locking.</b> Two requests carrying the same token used to both read
     * it as valid before either wrote, and both rotate it. Now every refresh,
     * logout and logout-all of a user first locks that user's row, so they run
     * one at a time, and the token is read only after the lock is held: the
     * second request sees what the first committed. Locking the token row alone
     * would not do: logout-all revokes with one UPDATE, and an UPDATE cannot see
     * a successor row that a concurrent refresh inserts after it started.
     *
     * <p><b>noRollbackFor.</b> Detecting reuse writes revocations and then fails
     * the request. Without this, the 401 would roll the revocations back.
     */
    @Transactional(noRollbackFor = AuthException.class)
    public IssuedTokens refresh(String rawRefreshToken, String ipAddress, String deviceInfo) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw AuthException.tokenInvalid("Refresh token missing");
        }
        String tokenHash = jwtTokenService.hashRefreshToken(rawRefreshToken);

        // 1. Find the owner without loading the token entity (see the repository).
        String userId = refreshTokenRepository.findUserIdByTokenHash(tokenHash)
                .orElseThrow(() -> AuthException.tokenInvalid("Refresh token not found"));

        // 2. Wait for any refresh, logout or logout-all of this user to commit.
        User user = userRepository.lockById(userId)
                .orElseThrow(() -> AuthException.tokenInvalid("Refresh token not found"));

        // 3. Read the token now, under the lock: the state is current.
        RefreshToken presented = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> AuthException.tokenInvalid("Refresh token not found"));

        if (!user.isEnabled()) {
            throw AuthException.accountDisabled();
        }
        if (presented.isExpired()) {
            throw AuthException.tokenInvalid("Refresh token expired");
        }
        if (!presented.isRevoked()) {
            return rotate(presented, tokenHash, user, ipAddress, deviceInfo);
        }
        return handleRevoked(presented, tokenHash, user, ipAddress, deviceInfo);
    }

    /** The normal case: the presented token is valid. It is retired and a successor takes its place. */
    private IssuedTokens rotate(RefreshToken presented, String presentedHash, User user,
                                String ipAddress, String deviceInfo) {
        Minted successor = mintRefreshToken(user, presented.getFamilyId(), ipAddress, deviceInfo);

        // presented is a managed entity: these changes are written at commit.
        presented.revoke(RevokeReason.ROTATED);
        presented.setReplacedById(successor.row().getId());

        graceStore.remember(presentedHash, successor.raw());
        log.info("Token refreshed userId={}", user.getId());
        return issue(user, successor.raw());
    }

    /**
     * The presented token was already revoked. Its revoke reason, and the state
     * of the token it was rotated into, tell an honest retry from a second holder.
     */
    private IssuedTokens handleRevoked(RefreshToken presented, String presentedHash, User user,
                                       String ipAddress, String deviceInfo) {
        RevokeReason reason = presented.getRevokeReason();

        if (reason == RevokeReason.SUPERSEDED) {
            // A replacement was issued to whoever presented this token's
            // predecessor; now this token shows up too. Two holders.
            throw reuseDetected(presented, user, ipAddress, deviceInfo);
        }
        if (reason != RevokeReason.ROTATED) {
            // LOGOUT, LOGOUT_ALL, REUSE_DETECTED, or revoked before reasons were
            // recorded: the session is over, but nothing suggests theft.
            throw AuthException.tokenInvalid("Refresh token is no longer valid");
        }

        RefreshToken successor = Optional.ofNullable(presented.getReplacedById())
                .flatMap(refreshTokenRepository::findById)
                .orElse(null);
        if (successor == null || successor.isExpired()) {
            throw AuthException.tokenInvalid("Refresh token is no longer valid");
        }

        if (successor.isValid()) {
            // The successor has never been used. Either another tab refreshed a
            // moment ago, or this device never received the successor.
            Optional<String> sameSuccessor = graceStore.successorOf(presentedHash)
                    .filter(raw -> jwtTokenService.hashRefreshToken(raw)
                            .equals(successor.getTokenHash()));
            if (sameSuccessor.isPresent()) {
                log.info("Rotated token presented within grace window userId={}", user.getId());
                return issue(user, sameSuccessor.get());
            }
            return supersede(presented, presentedHash, successor, user, ipAddress, deviceInfo);
        }

        if (successor.getRevokeReason() == RevokeReason.ROTATED
                || successor.getRevokeReason() == RevokeReason.SUPERSEDED) {
            // The successor has been used: someone else is carrying this session forward.
            throw reuseDetected(presented, user, ipAddress, deviceInfo);
        }
        // The successor ended by logout or an earlier detection.
        throw AuthException.tokenInvalid("Refresh token is no longer valid");
    }

    /**
     * The device lost the response that carried its successor, and the grace
     * window has passed. The unused successor is retired and a replacement goes
     * to the presenter. Safe because the successor provably never reached
     * anyone who used it; if it did reach a thief, the thief's next refresh
     * presents a SUPERSEDED token and is caught.
     */
    private IssuedTokens supersede(RefreshToken presented, String presentedHash,
                                   RefreshToken unusedSuccessor, User user,
                                   String ipAddress, String deviceInfo) {
        unusedSuccessor.revoke(RevokeReason.SUPERSEDED);
        Minted replacement = mintRefreshToken(user, presented.getFamilyId(), ipAddress, deviceInfo);
        presented.setReplacedById(replacement.row().getId());

        graceStore.remember(presentedHash, replacement.raw());
        log.info("Unused successor superseded userId={} family={}", user.getId(), presented.getFamilyId());
        return issue(user, replacement.raw());
    }

    /**
     * Two holders of one session. Revokes that session's family only: the
     * user's other devices keep their refresh tokens. Bumping the generation
     * kills every access token of the user; the other devices just refresh.
     */
    private AuthException reuseDetected(RefreshToken presented, User user,
                                        String ipAddress, String deviceInfo) {
        String userId   = user.getId();
        String email    = user.getEmail();
        String familyId = presented.getFamilyId();
        log.warn("Refresh token reuse detected userId={} family={} ip={}", userId, familyId, ipAddress);

        // Clears the persistence context: only the values read above are used after this.
        refreshTokenRepository.revokeFamily(familyId, RevokeReason.REUSE_DETECTED, Instant.now());
        bumpGeneration(userId);
        afterCommit(() -> securityEventProducer.publishAlert(new SecurityAlertEvent(
                null, userId, email, "REFRESH_TOKEN_REUSE", ipAddress, deviceInfo)));

        return AuthException.tokenInvalid("Refresh token is no longer valid");
    }

    // ── Logout ────────────────────────────────────────────────────────────────

    /** Ends this device's session: its access token now, its whole refresh family. */
    @Transactional
    public void logout(String userId, String accessToken, String rawRefreshToken) {
        // Revoke access token in Redis (API Gateway checks this on cold path).
        // Through the gateway this is always null: the gateway removes the JWT
        // (header and cookie) before forwarding, and writes the same revocation
        // mark itself after logout. It matters only for a direct internal call.
        if (accessToken != null) {
            String hash = jwtTokenService.hashAccessToken(accessToken);
            revocationStore.revoke(hash, jwtTokenService.accessTokenExpirySeconds());
        }

        if (rawRefreshToken != null && !rawRefreshToken.isBlank()) {
            // Same lock as refresh: a refresh in flight finishes first, and its
            // successor is then revoked with the rest of the family.
            userRepository.lockById(userId);
            String hash = jwtTokenService.hashRefreshToken(rawRefreshToken);
            refreshTokenRepository.findByTokenHashForUpdate(hash)
                    .filter(rt -> rt.getUser().getId().equals(userId))
                    .ifPresent(rt -> refreshTokenRepository.revokeFamily(
                            rt.getFamilyId(), RevokeReason.LOGOUT, Instant.now()));
        }

        log.info("User logged out userId={}", userId);
    }

    /** Ends every session of the user: every refresh token, and every access token through the generation. */
    @Transactional
    public void logoutAll(String userId) {
        // Under the lock no refresh can be half done: its successor is either
        // committed (and revoked below) or not yet created (and then refused).
        userRepository.lockById(userId);
        int revoked = refreshTokenRepository.revokeAllForUser(
                userId, RevokeReason.LOGOUT_ALL, Instant.now());
        bumpGeneration(userId);
        log.info("Revoked {} refresh tokens for userId={}", revoked, userId);
    }

    // ── Read ──────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public UserResponse getUser(String userId) {
        return userRepository.findActiveById(userId)
                .map(this::toUserResponse)
                .orElseThrow(() -> AuthException.tokenInvalid("User not found"));
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private record Minted(String raw, RefreshToken row) {}

    private Minted mintRefreshToken(User user, String familyId, String ipAddress, String deviceInfo) {
        // No cap on active sessions per user, on purpose (2026-11-21). The old cap
        // evicted the oldest session on the 6th login; the evicted device's next
        // refresh then read as token theft and logged the user out everywhere.
        // Planned instead: warn on the 3rd, 4th and 5th active session, reject the
        // 6th login outright. Rejecting never revokes a token, so it cannot trip
        // reuse detection.
        String raw = jwtTokenService.generateRefreshToken();
        RefreshToken row = RefreshToken.builder()
                .tokenHash(jwtTokenService.hashRefreshToken(raw))
                .user(user)
                .familyId(familyId)
                .expiresAt(Instant.now().plusSeconds(jwtTokenService.refreshTokenExpirySeconds()))
                .ipAddress(ipAddress)
                .deviceInfo(deviceInfo)
                .revoked(false)
                .build();
        // save() runs @PrePersist, which assigns the id the predecessor links to.
        return new Minted(raw, refreshTokenRepository.save(row));
    }

    /** A fresh access token plus the given refresh token, ready for the controller. */
    private IssuedTokens issue(User user, String rawRefreshToken) {
        // The current generation goes into the JWT. The gateway compares it with
        // Redis on every request; bumping the counter kills every token issued
        // before. Read under the user lock on refresh, so a logout-all cannot
        // slip between this read and the commit.
        long currentGen = tokenGenerations.current(user.getId());
        String accessToken = jwtTokenService.generateAccessToken(user, currentGen);
        AuthResponse body = AuthResponse.builder()
                .accessTokenExpiresIn(jwtTokenService.accessTokenExpirySeconds())
                .userId(user.getId())
                .username(user.getUsername())
                .role(user.getRole().name())
                .build();
        return new IssuedTokens(body, accessToken, rawRefreshToken);
    }

    /**
     * Best effort: the database revocation is what ends the sessions. Without
     * the bump, already-issued access tokens still live out their 15 minutes.
     */
    private void bumpGeneration(String userId) {
        try {
            tokenGenerations.increment(userId);
        } catch (Exception e) {
            log.error("token_gen not bumped userId={}: existing access tokens live until expiry", userId, e);
        }
    }

    /**
     * Runs once the transaction has committed, after the user lock is released,
     * and only if the revocation it reports was actually saved.
     */
    private void afterCommit(Runnable action) {
        Runnable guarded = () -> {
            try {
                action.run();
            } catch (Exception e) {
                log.error("After-commit action failed", e);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    guarded.run();
                }
            });
        } else {
            guarded.run();
        }
    }

    private UserResponse toUserResponse(User user) {
        return UserResponse.builder()
                .id(user.getId())
                .email(user.getEmail())
                .username(user.getUsername())
                .role(user.getRole().name())
                .tenantId(user.getTenantId())
                .enabled(user.isEnabled())
                .emailVerified(user.isEmailVerified())
                .createdAt(user.getCreatedAt())
                .build();
    }
}
