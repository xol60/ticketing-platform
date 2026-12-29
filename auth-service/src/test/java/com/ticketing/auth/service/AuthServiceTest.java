package com.ticketing.auth.service;

import com.ticketing.auth.domain.model.RefreshToken;
import com.ticketing.auth.domain.model.RefreshToken.RevokeReason;
import com.ticketing.auth.domain.model.User;
import com.ticketing.auth.domain.repository.RefreshTokenRepository;
import com.ticketing.auth.domain.repository.UserRepository;
import com.ticketing.auth.dto.request.LoginRequest;
import com.ticketing.auth.dto.request.RegisterRequest;
import com.ticketing.auth.dto.response.UserResponse;
import com.ticketing.auth.exception.AuthException;
import com.ticketing.auth.kafka.SecurityEventProducer;
import com.ticketing.auth.security.JwtTokenService;
import com.ticketing.auth.security.LoginAttemptStore;
import com.ticketing.auth.security.RefreshGraceStore;
import com.ticketing.auth.security.TokenGenerationStore;
import com.ticketing.auth.security.TokenRevocationStore;
import com.ticketing.common.events.SecurityAlertEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("AuthService")
class AuthServiceTest {

    @Mock UserRepository         userRepository;
    @Mock RefreshTokenRepository refreshTokenRepository;
    @Mock JwtTokenService        jwtTokenService;
    @Mock TokenRevocationStore   revocationStore;
    @Mock PasswordEncoder        passwordEncoder;
    @Mock TokenGenerationStore   tokenGenerations;
    @Mock SecurityEventProducer  securityEventProducer;
    @Mock RefreshGraceStore      graceStore;
    @Mock LoginAttemptStore      loginAttempts;

    @InjectMocks AuthService authService;

    private static User activeUser() {
        return User.builder()
                .id("user-001").email("alice@example.com").username("alice")
                .passwordHash("hashed").role(User.Role.USER)
                .enabled(true).build();
    }

    /** save() as JPA does it: @PrePersist assigns the id. */
    private void saveAssignsIds() {
        when(refreshTokenRepository.save(any())).thenAnswer(inv -> {
            RefreshToken t = inv.getArgument(0);
            t.prePersist();
            return t;
        });
    }

    // ── Register ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("register()")
    class Register {

        @Test
        @DisplayName("creates user when email and username are unique")
        void register_success() {
            var req = new RegisterRequest();
            req.setEmail("alice@example.com");
            req.setUsername("alice");
            req.setPassword("Password@1234");

            when(userRepository.existsByEmail(anyString())).thenReturn(false);
            when(userRepository.existsByUsername(anyString())).thenReturn(false);
            when(passwordEncoder.encode(anyString())).thenReturn("hashed");
            when(userRepository.save(any())).thenAnswer(inv -> {
                User u = inv.getArgument(0);
                u.prePersist();
                return u;
            });

            UserResponse response = authService.register(req);

            assertThat(response.getEmail()).isEqualTo("alice@example.com");
            assertThat(response.getUsername()).isEqualTo("alice");
            assertThat(response.getRole()).isEqualTo("USER");
            verify(userRepository).save(any(User.class));
        }

        @Test
        @DisplayName("throws when email already taken")
        void register_emailTaken() {
            var req = new RegisterRequest();
            req.setEmail("taken@example.com");
            req.setUsername("newuser");
            req.setPassword("Password@1234");

            when(userRepository.existsByEmail("taken@example.com")).thenReturn(true);

            assertThatThrownBy(() -> authService.register(req))
                    .isInstanceOf(AuthException.class)
                    .hasMessageContaining("Email already registered");
        }

        @Test
        @DisplayName("throws when username already taken")
        void register_usernameTaken() {
            var req = new RegisterRequest();
            req.setEmail("new@example.com");
            req.setUsername("takenuser");
            req.setPassword("Password@1234");

            when(userRepository.existsByEmail(anyString())).thenReturn(false);
            when(userRepository.existsByUsername("takenuser")).thenReturn(true);

            assertThatThrownBy(() -> authService.register(req))
                    .isInstanceOf(AuthException.class)
                    .hasMessageContaining("Username already taken");
        }
    }

    // ── Login ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("login()")
    class Login {

        private User user;

        @BeforeEach
        void setUp() {
            user = activeUser();
        }

        @Test
        @DisplayName("access token in the body, refresh token apart, new family per login")
        void login_success() {
            var req = new LoginRequest();
            req.setEmailOrUsername("alice@example.com");
            req.setPassword("Password@1234");

            when(userRepository.findByEmail("alice@example.com")).thenReturn(Optional.of(user));
            when(loginAttempts.take("user-001", "127.0.0.1")).thenReturn(Duration.ZERO);
            when(passwordEncoder.matches("Password@1234", "hashed")).thenReturn(true);
            when(tokenGenerations.current("user-001")).thenReturn(3L);
            when(jwtTokenService.generateAccessToken(user, 3L)).thenReturn("access.token");
            when(jwtTokenService.generateRefreshToken()).thenReturn("raw-refresh-token");
            when(jwtTokenService.hashRefreshToken("raw-refresh-token")).thenReturn("hashed-rt");
            when(jwtTokenService.refreshTokenExpirySeconds()).thenReturn(604800L);
            saveAssignsIds();

            IssuedTokens issued = authService.login(req, "127.0.0.1", "TestAgent");

            assertThat(issued.accessToken()).isEqualTo("access.token");
            assertThat(issued.body().getUserId()).isEqualTo("user-001");
            assertThat(issued.refreshToken()).isEqualTo("raw-refresh-token");
            verify(jwtTokenService).generateAccessToken(user, 3L); // current generation embedded

            ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
            verify(refreshTokenRepository).save(saved.capture()); // only the new session: none is evicted
            assertThat(saved.getValue().getFamilyId()).isNotBlank();
            assertThat(saved.getValue().getTokenHash()).isEqualTo("hashed-rt");
        }

        @Test
        @DisplayName("throws on wrong password and keeps the attempt counted")
        void login_wrongPassword() {
            var req = new LoginRequest();
            req.setEmailOrUsername("alice@example.com");
            req.setPassword("wrong");

            when(userRepository.findByEmail("alice@example.com")).thenReturn(Optional.of(user));
            when(loginAttempts.take("user-001", "127.0.0.1")).thenReturn(Duration.ZERO);
            when(passwordEncoder.matches("wrong", "hashed")).thenReturn(false);

            assertThatThrownBy(() -> authService.login(req, "127.0.0.1", "agent"))
                    .isInstanceOf(AuthException.class)
                    .hasMessageContaining("Invalid");

            verify(loginAttempts, never()).clear(any(), any());
        }

        @Test
        @DisplayName("throws when account is locked, without checking the password")
        void login_accountLocked() {
            var req = new LoginRequest();
            req.setEmailOrUsername("alice@example.com");
            req.setPassword("Password@1234");

            when(userRepository.findByEmail("alice@example.com")).thenReturn(Optional.of(user));
            when(loginAttempts.take("user-001", "127.0.0.1")).thenReturn(Duration.ofSeconds(300));

            assertThatThrownBy(() -> authService.login(req, "127.0.0.1", "agent"))
                    .isInstanceOf(AuthException.class)
                    .hasMessageContaining("locked");
            verifyNoInteractions(passwordEncoder);
        }
    }

    // ── Refresh ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("refresh()")
    class Refresh {

        private User user;
        private RefreshToken r1;   // the token the client presents
        private RefreshToken r2;   // what r1 was rotated into

        @BeforeEach
        void setUp() {
            user = activeUser();
            r1 = RefreshToken.builder()
                    .id("rt-1").tokenHash("hash-r1").user(user).familyId("fam-1")
                    .expiresAt(Instant.now().plusSeconds(3600)).revoked(false).build();
            r2 = RefreshToken.builder()
                    .id("rt-2").tokenHash("hash-r2").user(user).familyId("fam-1")
                    .expiresAt(Instant.now().plusSeconds(3600)).revoked(false).build();
        }

        /** The lookup sequence every refresh goes through: owner, user lock, token. */
        private void presenting(RefreshToken token) {
            when(jwtTokenService.hashRefreshToken("raw-r1")).thenReturn("hash-r1");
            when(refreshTokenRepository.findUserIdByTokenHash("hash-r1")).thenReturn(Optional.of("user-001"));
            when(userRepository.lockById("user-001")).thenReturn(Optional.of(user));
            when(refreshTokenRepository.findByTokenHashForUpdate("hash-r1")).thenReturn(Optional.of(token));
        }

        private void minting(String raw, String hash) {
            when(jwtTokenService.generateRefreshToken()).thenReturn(raw);
            when(jwtTokenService.hashRefreshToken(raw)).thenReturn(hash);
            when(jwtTokenService.refreshTokenExpirySeconds()).thenReturn(604800L);
            saveAssignsIds();
        }

        private void r1RotatedInto(RefreshToken successor) {
            r1.revoke(RevokeReason.ROTATED);
            r1.setReplacedById(successor.getId());
            when(refreshTokenRepository.findById(successor.getId())).thenReturn(Optional.of(successor));
        }

        private void assertPlainRejection() {
            assertThatThrownBy(() -> authService.refresh("raw-r1", "1.2.3.4", "agent"))
                    .isInstanceOf(AuthException.class);
            verify(refreshTokenRepository, never()).revokeFamily(any(), any(), any());
            verify(tokenGenerations, never()).increment(any());
            verifyNoInteractions(securityEventProducer);
        }

        private void assertTheftHandled() {
            assertThatThrownBy(() -> authService.refresh("raw-r1", "1.2.3.4", "agent"))
                    .isInstanceOf(AuthException.class)
                    .hasMessageContaining("no longer valid");
            verify(refreshTokenRepository).revokeFamily(eq("fam-1"), eq(RevokeReason.REUSE_DETECTED), any());
            verify(refreshTokenRepository, never()).revokeAllForUser(any(), any(), any()); // other devices untouched
            verify(tokenGenerations).increment("user-001"); // every access token of the user dies
            ArgumentCaptor<SecurityAlertEvent> alert = ArgumentCaptor.forClass(SecurityAlertEvent.class);
            verify(securityEventProducer).publishAlert(alert.capture());
            assertThat(alert.getValue().getAlertType()).isEqualTo("REFRESH_TOKEN_REUSE");
        }

        @Test
        @DisplayName("locks the user before reading the token")
        void refresh_lockOrder() {
            presenting(r1);
            minting("raw-r2", "hash-r2");

            authService.refresh("raw-r1", "1.2.3.4", "agent");

            InOrder order = inOrder(refreshTokenRepository, userRepository);
            order.verify(refreshTokenRepository).findUserIdByTokenHash("hash-r1");
            order.verify(userRepository).lockById("user-001");
            order.verify(refreshTokenRepository).findByTokenHashForUpdate("hash-r1");
        }

        @Test
        @DisplayName("valid token: rotates within the family and remembers the successor")
        void refresh_rotates() {
            presenting(r1);
            minting("raw-r2", "hash-r2");

            IssuedTokens issued = authService.refresh("raw-r1", "1.2.3.4", "agent");

            assertThat(issued.refreshToken()).isEqualTo("raw-r2");
            assertThat(r1.isRevoked()).isTrue();
            assertThat(r1.getRevokeReason()).isEqualTo(RevokeReason.ROTATED);

            ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
            verify(refreshTokenRepository).save(saved.capture());
            assertThat(saved.getValue().getFamilyId()).isEqualTo("fam-1");
            assertThat(r1.getReplacedById()).isEqualTo(saved.getValue().getId());
            verify(graceStore).remember("hash-r1", "raw-r2");
        }

        @Test
        @DisplayName("rotated token inside the grace window: same successor, nothing minted")
        void refresh_graceReturnsSameSuccessor() {
            presenting(r1);
            r1RotatedInto(r2);
            when(graceStore.successorOf("hash-r1")).thenReturn(Optional.of("raw-r2"));
            when(jwtTokenService.hashRefreshToken("raw-r2")).thenReturn("hash-r2");

            IssuedTokens issued = authService.refresh("raw-r1", "1.2.3.4", "agent");

            assertThat(issued.refreshToken()).isEqualTo("raw-r2");
            assertThat(r2.isValid()).isTrue();
            verify(refreshTokenRepository, never()).save(any());
            verifyNoInteractions(securityEventProducer);
        }

        @Test
        @DisplayName("rotated token after the window, successor never used: supersede, no alarm")
        void refresh_supersedesUnusedSuccessor() {
            presenting(r1);
            r1RotatedInto(r2);
            when(graceStore.successorOf("hash-r1")).thenReturn(Optional.empty());
            minting("raw-r2b", "hash-r2b");

            IssuedTokens issued = authService.refresh("raw-r1", "1.2.3.4", "agent");

            assertThat(issued.refreshToken()).isEqualTo("raw-r2b");
            assertThat(r2.getRevokeReason()).isEqualTo(RevokeReason.SUPERSEDED);
            assertThat(r1.getReplacedById()).isNotEqualTo("rt-2").isNotNull();
            verify(graceStore).remember("hash-r1", "raw-r2b");
            verify(tokenGenerations, never()).increment(any());
            verifyNoInteractions(securityEventProducer);
        }

        @Test
        @DisplayName("rotated token whose successor was used: theft, only this family revoked")
        void refresh_successorUsed_isTheft() {
            presenting(r1);
            r2.revoke(RevokeReason.ROTATED);
            r1RotatedInto(r2);

            assertTheftHandled();
        }

        @Test
        @DisplayName("superseded token presented: theft")
        void refresh_superseded_isTheft() {
            r1.revoke(RevokeReason.SUPERSEDED);
            presenting(r1);

            assertTheftHandled();
        }

        @Test
        @DisplayName("token from a logged-out session: plain 401, no alarm")
        void refresh_loggedOut_isPlainRejection() {
            r1.revoke(RevokeReason.LOGOUT);
            presenting(r1);

            assertPlainRejection();
        }

        @Test
        @DisplayName("token revoked before reasons existed: plain 401, no alarm")
        void refresh_legacyRevoked_isPlainRejection() {
            r1.setRevoked(true); // revokeReason stays null, as on rows from before V2
            presenting(r1);

            assertPlainRejection();
        }

        @Test
        @DisplayName("rotated token whose successor was logged out: plain 401, no alarm")
        void refresh_successorLoggedOut_isPlainRejection() {
            presenting(r1);
            r2.revoke(RevokeReason.LOGOUT);
            r1RotatedInto(r2);

            assertPlainRejection();
        }

        @Test
        @DisplayName("no cookie: rejected before any lookup")
        void refresh_missingCookie() {
            assertThatThrownBy(() -> authService.refresh(null, "1.2.3.4", "agent"))
                    .isInstanceOf(AuthException.class)
                    .hasMessageContaining("missing");
            verifyNoInteractions(refreshTokenRepository, userRepository);
        }

        @Test
        @DisplayName("disabled account cannot refresh")
        void refresh_disabledUser() {
            user.setEnabled(false);
            presenting(r1);

            assertThatThrownBy(() -> authService.refresh("raw-r1", "1.2.3.4", "agent"))
                    .isInstanceOf(AuthException.class)
                    .hasMessageContaining("disabled");
            assertThat(r1.isRevoked()).isFalse();
        }

        @Test
        @DisplayName("theft still revokes the family when the generation bump fails")
        void refresh_theft_genBumpFails() {
            r1.revoke(RevokeReason.SUPERSEDED);
            presenting(r1);
            doThrow(new RuntimeException("redis down")).when(tokenGenerations).increment("user-001");

            assertThatThrownBy(() -> authService.refresh("raw-r1", "1.2.3.4", "agent"))
                    .isInstanceOf(AuthException.class); // a 401, not a 500 that would roll back
            verify(refreshTokenRepository).revokeFamily(eq("fam-1"), eq(RevokeReason.REUSE_DETECTED), any());
        }

        @Test
        @DisplayName("a 401 from refresh does not roll back what it wrote")
        void refresh_commitsOnAuthException() throws Exception {
            Transactional tx = AuthService.class
                    .getMethod("refresh", String.class, String.class, String.class)
                    .getAnnotation(Transactional.class);

            assertThat(tx.noRollbackFor()).contains(AuthException.class);
        }
    }

    // ── Logout ────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("logout() / logoutAll()")
    class Logout {

        private User user;
        private RefreshToken r1;

        @BeforeEach
        void setUp() {
            user = activeUser();
            r1 = RefreshToken.builder()
                    .id("rt-1").tokenHash("hash-r1").user(user).familyId("fam-1")
                    .expiresAt(Instant.now().plusSeconds(3600)).revoked(false).build();
        }

        @Test
        @DisplayName("logout revokes this device's family and the access token")
        void logout_revokesFamily() {
            when(jwtTokenService.hashAccessToken("access")).thenReturn("hash-a");
            when(jwtTokenService.accessTokenExpirySeconds()).thenReturn(900L);
            when(jwtTokenService.hashRefreshToken("raw-r1")).thenReturn("hash-r1");
            when(refreshTokenRepository.findByTokenHashForUpdate("hash-r1")).thenReturn(Optional.of(r1));

            authService.logout("user-001", "access", "raw-r1");

            verify(revocationStore).revoke("hash-a", 900L);
            verify(userRepository).lockById("user-001");
            verify(refreshTokenRepository).revokeFamily(eq("fam-1"), eq(RevokeReason.LOGOUT), any());
            verify(tokenGenerations, never()).increment(any()); // other devices keep working
        }

        @Test
        @DisplayName("logout ignores a refresh cookie that belongs to another user")
        void logout_foreignCookie() {
            when(jwtTokenService.hashRefreshToken("raw-r1")).thenReturn("hash-r1");
            when(refreshTokenRepository.findByTokenHashForUpdate("hash-r1")).thenReturn(Optional.of(r1));

            authService.logout("someone-else", null, "raw-r1");

            verify(refreshTokenRepository, never()).revokeFamily(any(), any(), any());
        }

        @Test
        @DisplayName("logout-all locks the user, revokes every token, bumps the generation")
        void logoutAll_revokesEverything() {
            authService.logoutAll("user-001");

            InOrder order = inOrder(userRepository, refreshTokenRepository, tokenGenerations);
            order.verify(userRepository).lockById("user-001");
            order.verify(refreshTokenRepository).revokeAllForUser(eq("user-001"), eq(RevokeReason.LOGOUT_ALL), any());
            order.verify(tokenGenerations).increment("user-001");
        }
    }
}
