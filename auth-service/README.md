# Auth Service

**Port:** 8081

Manages user identity: registration, login, JWT issuance (access + refresh tokens), token revocation, and logout. All other services trust the `X-User-Id` / `X-User-Role` headers injected by the API Gateway — they never re-validate tokens themselves.

---

## Responsibilities

- User registration and credential storage (bcrypt hashed passwords)
- Login / logout / refresh token flows
- JWT (HMAC-SHA256) issuance with short-lived access tokens and long-lived refresh tokens
- Token revocation via Redis (blacklist by `jti`)
- Device and IP tracking per session

---

## Internal Architecture

```
AuthController
  → AuthService
      ├── Register: hash password → save user → issue tokens
      ├── Login:    check account state → count the attempt → verify password → issue tokens
      ├── Refresh:  validate refresh token → revoke old → issue new pair
      └── Logout:   revoke access + refresh tokens in Redis
```

### Token design

| Token | TTL | Storage |
|-------|-----|---------|
| Access token (JWT) | 15 minutes | Client only |
| Refresh token (JWT) | 7 days | Client + Redis (for revocation) |

JWT payload: `sub` (userId), `role`, `jti` (unique ID), `iat`, `exp`.

The gateway validates access tokens by checking:
1. Signature (shared `JWT_SECRET`)
2. Expiry
3. Redis revocation set (`revoked:{jti}`)

### Password guessing

Five wrong passwords for one account from one IP address, then that address waits 15 minutes
for that account (`423`, with the seconds left). `LoginAttemptStore` keeps the count in
redis-security under `login_attempts:{userId}:{ip}`:

- **Account + address**, not account alone: otherwise anyone could lock a buyer out before a sale.
- **Counted before the password is checked**, in one Lua script, so guesses sent together
  still get five checks in all.
- **Not in the `users` table**: a failed login throws, which rolled the old count back with the
  transaction. `failed_login_attempts` and `locked_until` are no longer used.

It does not stop someone guessing from many addresses.

### Master/slave consistency

After login or registration, a 5-second "sticky master" window forces reads for that user to go to the master DB. This prevents a replication lag window where a freshly registered user would appear not to exist. Implemented via `DataSourceRoutingContext` + `ReplicationConsistencyAspect`.

---

## API Endpoints

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `POST` | `/api/auth/register` | No | Create new user account |
| `POST` | `/api/auth/login` | No | Login; sets both token cookies |
| `POST` | `/api/auth/refresh` | No (refresh cookie) | Rotate the refresh token; replaces both cookies |
| `POST` | `/api/auth/logout` | Yes | Revoke this device's session; clears both cookies |
| `POST` | `/api/auth/logout-all` | Yes | Revoke all sessions for this user; clears both cookies |
| `GET` | `/api/auth/me` | Yes | Get current user profile |

Tokens never appear in a response body. Both are HttpOnly, SameSite=Strict
cookies: `access_token` (Path=/api, 15 min) and `refresh_token`
(Path=/api/auth, 7 days). The gateway reads `access_token`, or an
`Authorization: Bearer` header from non-browser clients, and removes the token
before forwarding. Scripts get the token from curl's cookie jar
(see `tests/stress-test.sh`). `AUTH_COOKIE_SECURE=false` only for local http.

---

## Normal Flow — Login

```
POST /api/auth/login { emailOrUsername, password }
  → Load user from DB (master); 5 wrong passwords from this IP → 423
  → Verify bcrypt password
  → New refresh-token family (one per device session)
  → Store SHA-256 of the refresh token in refresh_tokens
  → Set-Cookie: access_token (JWT, 15m) + refresh_token (opaque, 7d)
  → Body: { userId, username, role, accessTokenExpiresIn }
```

## Normal Flow — Refresh

```
POST /api/auth/refresh            (browser attaches the refresh_token cookie)
  → Find the token's owner, lock the user row (SELECT … FOR UPDATE)
  → Read the token under that lock
  → Valid: revoke it (ROTATED), issue a successor in the same family
  → Already ROTATED, successor unused: same successor (within 60 s) or a
    replacement (SUPERSEDED) — a retry, not theft
  → Successor already used, or token SUPERSEDED: theft — revoke the family,
    bump token_gen, publish REFRESH_TOKEN_REUSE
  → Revoked by logout: plain 401
  → Set-Cookie: both tokens replaced
```

---

## Failure Flows

| Scenario | Response |
|----------|----------|
| Email already registered | `409 Conflict` |
| Wrong password | `401 Unauthorized` |
| Expired access token | `401 Unauthorized` (client should refresh) |
| Expired or revoked refresh token | `401 Unauthorized` (user must log in again) |
| Account not found | `404 Not Found` |

---

## Dependencies

- **PostgreSQL** — user accounts (`auth_db`)
- **Redis** — refresh token storage, access token revocation set (`revoked:{jti}`)
