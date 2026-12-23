import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { Navigate, useLocation } from 'react-router-dom';
import type { SessionUser } from '@dsp/shared';
import { api, ApiError, setUnauthorizedHandler, UNEXPECTED_ANSWER } from '../api/client';

interface AuthState {
  user: SessionUser | null;
  loading: boolean;
  /** Password sign-in; `directory`: the LDAP directory chosen on the login page (none: the first one). */
  login(username: string, password: string, directory?: string): Promise<void>;
  /** Sign in with the TLS client certificate the browser presented. */
  loginWithCertificate(): Promise<void>;
  /** Why automatic certificate sign-in failed, if it was attempted. */
  certificateError: string | null;
  /** Why the previous session ended (timed out), shown on the login page. */
  sessionNotice: string | null;
  /** The notice-and-consent banner must be acknowledged before signing in (the server enforces it). */
  consentRequired: boolean;
  acknowledgeConsent(): Promise<void>;
  /**
   * Ends the session. Never rejects: when the server could not be told (the network dropped, a
   * 502 during a restart), the user stays signed in here and `signOutError` says so (P2-FEC-06).
   */
  logout(): Promise<void>;
  /** Why the last sign-out did not happen; the session is still open. Null after a sign-out that worked, or when dismissed. */
  signOutError: string | null;
  dismissSignOutError(): void;
}

interface MeResponse {
  user: SessionUser | null;
  certificateError?: string;
  consentRequired?: boolean;
}

const AuthContext = createContext<AuthState | null>(null);

const NOT_THE_PORTAL = 'The answer did not come from the portal, so the session may still be open.';

/**
 * Leaving the portal for another site: signing out at the identity provider after signing out
 * here (a plain navigation, which the CSP's form-action does not govern). An object, so tests can
 * replace it.
 */
export const browser = {
  leave(url: string) {
    window.location.assign(url);
  },
};

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<SessionUser | null>(null);
  const [loading, setLoading] = useState(true);
  const [certificateError, setCertificateError] = useState<string | null>(null);
  const [consentRequired, setConsentRequired] = useState(false);
  const [signOutError, setSignOutError] = useState<string | null>(null);
  const [sessionNotice, setSessionNotice] = useState<string | null>(null);
  const qc = useQueryClient();

  /** Reads the session: who is signed in, and whether the consent banner comes first. */
  const checkSession = useCallback(async () => {
    const r = await api.get<MeResponse>('/api/auth/me');
    setUser(r.user);
    setCertificateError(r.certificateError ?? null);
    setConsentRequired(!!r.consentRequired);
  }, []);

  useEffect(() => {
    let cancelled = false;
    checkSession()
      .catch((e) => {
        if (!(e instanceof ApiError && e.status === 401)) console.error(e);
      })
      .finally(() => !cancelled && setLoading(false));
    return () => {
      cancelled = true;
    };
  }, [checkSession]);

  // The session check that follows a session's end, while it is on its way.
  const ending = useRef<Promise<void> | null>(null);
  useEffect(() => {
    setUnauthorizedHandler((expired) => {
      if (expired) setSessionNotice(expired);
      // P2-FEC-13: when a session has gone, every request of the page is answered 401. They are one
      // ended session, handled once. Each used to clear the cache and ask /api/auth/me on its own;
      // with certificate sign-in each of those was a sign-in on the server, counted against the
      // address's limit, and the answers raced.
      if (ending.current) return;
      setUser(null);
      // The session a failed sign-out left open is over now: its notice is not for whoever signs in next.
      setSignOutError(null);
      qc.clear();
      // The session is gone (signed out elsewhere, or expired): a new one may need the banner first.
      ending.current = checkSession()
        .catch(() => undefined)
        .finally(() => {
          ending.current = null;
        });
    });
  }, [qc, checkSession]);

  /** A sign-in the server refused because the banner was not acknowledged shows the banner. */
  const signIn = useCallback(
    async (fn: () => Promise<{ user: SessionUser }>) => {
      try {
        const r = await fn();
        qc.clear();
        setSessionNotice(null);
        setSignOutError(null);
        setUser(r.user);
      } catch (e) {
        if (e instanceof ApiError && e.code === 'consent_required') setConsentRequired(true);
        throw e;
      }
    },
    [qc],
  );

  const login = useCallback(
    (username: string, password: string, directory?: string) =>
      signIn(() => api.post<{ user: SessionUser }>('/api/auth/login', directory ? { username, password, directory } : { username, password })),
    [signIn],
  );

  const loginWithCertificate = useCallback(async () => {
    await signIn(() => api.post<{ user: SessionUser }>('/api/auth/x509'));
    setCertificateError(null);
  }, [signIn]);

  const acknowledgeConsent = useCallback(async () => {
    await api.post('/api/auth/consent');
    // With certificate auto-login, the browser's certificate may now sign the user in.
    await checkSession();
  }, [checkSession]);

  const logout = useCallback(async () => {
    let next: string | undefined;
    try {
      // redirect: after a single sign-on, the provider's sign-out (the portal's session is over already).
      const r = await api.post<{ ok?: boolean; consentRequired?: boolean; redirect?: string } | string | undefined>('/api/auth/logout');
      // The API's own answer says ok. A 2xx without it came from something in between (a gateway's
      // sign-in page, a captive portal): the API never ended the session.
      if (typeof r !== 'object' || r === null || r.ok !== true) {
        setSignOutError(NOT_THE_PORTAL);
        return;
      }
      setConsentRequired(!!r.consentRequired);
      next = r.redirect;
    } catch (e) {
      // P2-FEC-06: the login page used to appear whatever the answer. A request that never reached
      // the API (the network dropped, a 502 or 503 during a restart) leaves the session and its
      // cookie valid: the next person at this computer who reloaded the page was signed in as this
      // user. Only an answer that says the session is over counts: success, or 401 (it was over
      // already). Otherwise the user stays signed in here and is told.
      if (!(e instanceof ApiError && e.status === 401)) {
        // A 2xx that is not JSON is refused by the client itself: the same case as above.
        setSignOutError(e instanceof ApiError ? (e.code === UNEXPECTED_ANSWER ? NOT_THE_PORTAL : e.message) : 'The server could not be reached.');
        return;
      }
    }
    setSignOutError(null);
    qc.clear();
    setUser(null);
    if (next && /^https?:\/\//i.test(next)) browser.leave(next);
  }, [qc]);

  const dismissSignOutError = useCallback(() => setSignOutError(null), []);

  const value = useMemo(
    () => ({
      user,
      loading,
      login,
      loginWithCertificate,
      certificateError,
      sessionNotice,
      consentRequired,
      acknowledgeConsent,
      logout,
      signOutError,
      dismissSignOutError,
    }),
    [
      user,
      loading,
      login,
      loginWithCertificate,
      certificateError,
      sessionNotice,
      consentRequired,
      acknowledgeConsent,
      logout,
      signOutError,
      dismissSignOutError,
    ],
  );
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used inside AuthProvider');
  return ctx;
}

/** The authenticated user; only use below <RequireAuth>. */
export function useUser(): SessionUser {
  const { user } = useAuth();
  if (!user) throw new Error('No authenticated user');
  return user;
}

/**
 * Navigation state of the page signing in leads to: the page remembered on the way to the sign-in
 * page (a link that was followed, or where the previous session ended, perhaps somebody else's).
 */
export const SIGNED_IN_STATE = { signedIn: true } as const;

/**
 * Whether this page was reached by signing in. A page the new account may not open is then not
 * shown as refused: the remembered page simply does not apply to it, so it starts at the home page.
 */
export function useJustSignedIn(): boolean {
  const location = useLocation();
  return (location.state as { signedIn?: boolean } | null)?.signedIn === true;
}

export function RequireAuth({ children }: { children: ReactNode }) {
  const { user, loading } = useAuth();
  const location = useLocation();
  if (loading) return <div className="page-loading"><span className="spinner" /></div>;
  if (!user) return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />;
  return <>{children}</>;
}

export function RequireAdmin({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  const justSignedIn = useJustSignedIn();
  if (!user?.isAdmin) {
    if (justSignedIn) return <Navigate to="/" replace />;
    return (
      <div className="empty-state">
        <h2>Administrators only</h2>
        <p>You need administrator rights to view this page.</p>
      </div>
    );
  }
  return <>{children}</>;
}
