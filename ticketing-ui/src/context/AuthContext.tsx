import { createContext, useContext, useEffect, useState, type ReactNode } from 'react';
import { authApi } from '../api/auth';
import type { User, Role } from '../types';

interface AuthState {
  user: User | null;
  loading: boolean;
  /**
   * Log in with either a username OR an email address — the backend resolves
   * either against {@code users.username} / {@code users.email}.
   */
  login: (emailOrUsername: string, password: string) => Promise<void>;
  register: (email: string, username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
  isAuthenticated: boolean;
  hasRole: (role: Role) => boolean;
}

const AuthContext = createContext<AuthState | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<User | null>(null);
  const [loading, setLoading] = useState(true);

  // ── Restore session on mount ─────────────────────────────────────────────
  // Tokens are HttpOnly cookies, so there is nothing to look at locally: ask
  // the server. Without a session this costs a 401 on /me and one on
  // /refresh, then the user is simply anonymous.
  useEffect(() => {
    // Builds before the cookie change kept tokens here. Drop the leftovers.
    localStorage.removeItem('accessToken');
    localStorage.removeItem('refreshToken');

    authApi.currentUser()
      .then(setUser)
      .catch(() => setUser(null))
      .finally(() => setLoading(false));
  }, []);

  // Login sets both cookies; the body carries no token. /me then gives the
  // full User from one canonical source.
  const login = async (emailOrUsername: string, password: string) => {
    await authApi.login({ emailOrUsername, password });
    setUser(await authApi.me());
  };

  // Register is USER-only — the backend ignores any client-supplied role.
  // ADMIN / EVENT_OWNER promotion happens through admin endpoints, not signup.
  // Register returns the new user, not tokens, so sign in right after.
  const register = async (email: string, username: string, password: string) => {
    await authApi.register({ email, username, password });
    await login(email, password);
  };

  // Only the server can remove HttpOnly cookies: its response to /logout
  // expires both. If that call fails, the cookies stay and a reload finds the
  // session still alive — script has no way to drop them itself.
  const logout = async () => {
    try { await authApi.logout(); } catch { /* the UI still shows logged out */ }
    setUser(null);
  };

  const hasRole = (role: Role) => user?.role === role;

  return (
    <AuthContext.Provider value={{
      user, loading, login, register, logout,
      isAuthenticated: !!user,
      hasRole,
    }}>
      {children}
    </AuthContext.Provider>
  );
}

export function useAuth() {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used within AuthProvider');
  return ctx;
}
