package com.ticketing.auth.domain.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(
    name = "refresh_tokens",
    indexes = {
        @Index(name = "idx_rt_token_hash", columnList = "token_hash", unique = true),
        @Index(name = "idx_rt_user_id",    columnList = "user_id"),
        @Index(name = "idx_rt_family_id",  columnList = "family_id")
    }
)
@Getter @Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RefreshToken {

    /** Why a token stopped being usable. Decides whether presenting it again is suspicious. */
    public enum RevokeReason {
        /** Exchanged for its successor. Presenting it again is normal only while the successor is unused. */
        ROTATED,
        /** Its predecessor was presented after it was minted, and a replacement was issued in its place. */
        SUPERSEDED,
        /** The device logged out. */
        LOGOUT,
        /** The user logged out of every device. */
        LOGOUT_ALL,
        /** Its family was revoked because two holders were detected. */
        REUSE_DETECTED
    }

    @Id
    @Column(updatable = false, nullable = false)
    private String id;

    /** SHA-256 hash of the raw token — never store raw token in DB */
    @Column(name = "token_hash", nullable = false, unique = true)
    private String tokenHash;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    /** Shared by every token rotated from the same login: one family per device session. */
    @Column(name = "family_id", nullable = false, updatable = false)
    private String familyId;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(nullable = false)
    private boolean revoked = false;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    /** Null while valid, and on rows revoked before reasons were recorded. */
    @Enumerated(EnumType.STRING)
    @Column(name = "revoke_reason", length = 20)
    private RevokeReason revokeReason;

    /** Id of the token this one was rotated into; null until rotated. */
    @Column(name = "replaced_by_id", length = 36)
    private String replacedById;

    @Column(name = "device_info", length = 255)
    private String deviceInfo;

    @Column(name = "ip_address", length = 45)
    private String ipAddress;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    @PrePersist
    public void prePersist() {
        if (this.id == null) {
            this.id = UUID.randomUUID().toString();
        }
    }

    public boolean isExpired() {
        return Instant.now().isAfter(expiresAt);
    }

    public boolean isValid() {
        return !revoked && !isExpired();
    }

    public void revoke(RevokeReason reason) {
        this.revoked = true;
        this.revokedAt = Instant.now();
        this.revokeReason = reason;
    }
}
