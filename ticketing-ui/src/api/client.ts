import axios from 'axios';

// Both tokens live in HttpOnly cookies set by the server. This code never sees
// either one: the browser attaches access_token to every /api call and
// refresh_token to /api/auth/* by itself (same origin), and Set-Cookie on the
// responses replaces them. Nothing auth-related is kept in localStorage.

declare module 'axios' {
  interface AxiosRequestConfig {
    /** On a dead session, reject instead of sending the user to /login.
     *  For the "am I logged in?" probe on startup, where anonymous is normal. */
    skipAuthRedirect?: boolean;
  }
}

const api = axios.create({ baseURL: '/' });

// ── Auto-refresh on 401 ───────────────────────────────────────────────────────

// A 401 from these means "wrong password" or "session over", not "access
// token expired": refreshing would not help, and on a refresh would loop.
const NO_REFRESH = ['/api/auth/login', '/api/auth/register', '/api/auth/refresh'];

// One refresh at a time per tab: concurrent 401s wait for the same one.
let refreshing: Promise<void> | null = null;

api.interceptors.response.use(
  (res) => res,
  async (error) => {
    const original = error.config;
    const url: string = original?.url ?? '';
    if (error.response?.status === 401 && !original._retry && !NO_REFRESH.some((p) => url.startsWith(p))) {
      original._retry = true;
      try {
        if (!refreshing) {
          refreshing = axios.post('/api/auth/refresh')
            .then(() => undefined)
            .finally(() => { refreshing = null; });
        }
        await refreshing;
        // The new access_token cookie is already in the jar: just send again.
        return api(original);
      } catch {
        // The session is over (logged out, revoked, expired).
        if (!original.skipAuthRedirect) {
          window.location.href = '/login';
        }
      }
    }
    return Promise.reject(error);
  }
);

export default api;
