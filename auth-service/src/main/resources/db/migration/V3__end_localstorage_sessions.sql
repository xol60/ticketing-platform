-- End every session that existed before tokens moved into HttpOnly cookies.
--
-- Those refresh tokens were handed to the UI in JSON and stored in the
-- browser's localStorage, where any injected script could read them. The new
-- UI never sends them again, so nothing legitimate depends on them; left
-- valid, a copied one would still work for up to 7 days by putting it in a
-- cookie by hand. LOGOUT_ALL makes a later reuse a plain 401, not a theft alarm.
-- Everyone logs in once more.

UPDATE refresh_tokens
SET    revoked       = TRUE,
       revoked_at    = NOW(),
       revoke_reason = 'LOGOUT_ALL'
WHERE  revoked = FALSE;
