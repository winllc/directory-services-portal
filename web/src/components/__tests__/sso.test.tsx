import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { App } from '../../App';
import { AuthProvider, browser } from '../../lib/auth';
import { api as portalApi } from '../../api/client';
import { ToastProvider } from '../ui';
import { ssoErrorMessage } from '../../pages/LoginPage';

function mockApi(auth: unknown) {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) => {
      const path = url.split('?')[0];
      const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
      if (path === '/api/info') return json({ mode: 'ldap', connected: true, version: '1', auth });
      if (path === '/api/auth/me') return json({ user: null, consentRequired: false });
      return json({ error: 'not found' }, 404);
    }),
  );
}

const renderAt = (entry: string) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[entry]}>
        <ToastProvider>
          <AuthProvider>
            <App />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('single sign-on on the login page', () => {
  it('offers each configured provider as a link next to password sign-in', async () => {
    mockApi({
      password: true,
      x509: false,
      x509AutoLogin: false,
      sso: [
        { id: 'oidc', label: 'Sign in with Entra ID', url: '/api/auth/sso/authorize/oidc' },
        { id: 'saml', label: 'Sign in with ADFS', url: '/api/auth/sso/saml/authenticate/saml' },
      ],
    });
    renderAt('/login');
    const entra = await screen.findByRole('link', { name: /Sign in with Entra ID/ });
    expect(entra.getAttribute('href')).toBe('/api/auth/sso/authorize/oidc');
    expect(screen.getByRole('link', { name: /Sign in with ADFS/ }).getAttribute('href')).toBe('/api/auth/sso/saml/authenticate/saml');
    expect(screen.getByLabelText('Username')).toBeTruthy();
  });

  it('shows no provider when none is configured', async () => {
    mockApi({ password: true, x509: false, x509AutoLogin: false, sso: [] });
    renderAt('/login');
    await screen.findByLabelText('Username');
    expect(screen.queryByRole('link', { name: /Sign in with/ })).toBeNull();
  });

  it('explains why a single sign-on came back refused', async () => {
    mockApi({ password: false, x509: false, x509AutoLogin: false, sso: [{ id: 'oidc', label: 'Sign in with Okta', url: '/api/auth/sso/authorize/oidc' }] });
    renderAt('/login?sso_error=no_account');
    expect(await screen.findByText(/no directory account matches it/)).toBeTruthy();
    expect(screen.queryByLabelText('Username')).toBeNull();
    expect(ssoErrorMessage(null)).toBeNull();
    expect(ssoErrorMessage('consent')).toMatch(/notice and consent/);
    expect(ssoErrorMessage('busy')).toMatch(/Wait a minute/);
    expect(ssoErrorMessage('anything-else')).toMatch(/did not complete/);
  });

  it('after signing out goes on to the provider when the API says so, and says so on return', async () => {
    const alice = { username: 'alice', dn: 'uid=alice,dc=x', displayName: 'Alice Anderson', groups: [], isAdmin: false, authMethod: 'oidc' };
    let signedIn = true;
    const end = 'https://idp.example/logout?client_id=portal&post_logout_redirect_uri=https%3A%2F%2Fportal.example%2Flogin%3Fsigned_out';
    const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
      const path = url.split('?')[0];
      const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
      if (path === '/api/info') return json({ mode: 'ldap', connected: true, version: '1', auth: { password: true, x509: false, x509AutoLogin: false, sso: [] } });
      if (path === '/api/auth/me') return json({ user: signedIn ? alice : null, consentRequired: false });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features: [] });
      if (path === '/api/auth/logout' && init?.method === 'POST') {
        signedIn = false;
        return json({ ok: true, consentRequired: false, redirect: end });
      }
      return json([]);
    });
    vi.stubGlobal('fetch', fetchMock);
    const leave = vi.spyOn(browser, 'leave').mockImplementation(() => undefined);
    renderAt('/');
    const signOut = await screen.findAllByRole('button', { name: 'Sign out' });
    signOut[0].click();
    await vi.waitFor(() => expect(leave).toHaveBeenCalledWith(end));
    // The portal's own session was ended first, by the API call.
    expect(fetchMock.mock.calls.some((c) => (c as unknown as [string])[0] === '/api/auth/logout')).toBe(true);
  });

  it('signs out here only when the API names no provider sign-out', async () => {
    const alice = { username: 'alice', dn: 'uid=alice,dc=x', displayName: 'Alice Anderson', groups: [], isAdmin: false, authMethod: 'password' };
    let signedIn = true;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string, init?: RequestInit) => {
        const path = url.split('?')[0];
        const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
        if (path === '/api/info') return json({ mode: 'ldap', connected: true, version: '1', auth: { password: true, x509: false, x509AutoLogin: false, sso: [] } });
        if (path === '/api/auth/me') return json({ user: signedIn ? alice : null, consentRequired: false });
        if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features: [] });
        if (path === '/api/auth/logout' && init?.method === 'POST') {
          signedIn = false;
          return json({ ok: true, consentRequired: false });
        }
        return json([]);
      }),
    );
    const leave = vi.spyOn(browser, 'leave').mockImplementation(() => undefined);
    renderAt('/');
    (await screen.findAllByRole('button', { name: 'Sign out' }))[0].click();
    expect(await screen.findByLabelText('Username')).toBeTruthy();
    expect(leave).not.toHaveBeenCalled();
  });

  // P2-FEC-06: a sign-out the server never received used to show the login page over a session that still worked.
  describe('a sign-out that fails', () => {
    const alice = { username: 'alice', dn: 'uid=alice,dc=x', displayName: 'Alice Anderson', groups: [], isAdmin: false, authMethod: 'password' };
    const api = (logout: () => Response | Promise<Response>, signedIn: () => boolean = () => true, signIn?: () => void) =>
      vi.fn(async (url: string, init?: RequestInit) => {
        const path = url.split('?')[0];
        const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
        if (path === '/api/info') return json({ mode: 'ldap', connected: true, version: '1', auth: { password: true, x509: false, x509AutoLogin: false, sso: [] } });
        if (path === '/api/auth/login' && init?.method === 'POST') {
          signIn?.();
          return json({ user: alice });
        }
        if (path === '/api/auth/me') return json({ user: signedIn() ? alice : null, consentRequired: false });
        if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features: [] });
        if (path === '/api/auth/logout' && init?.method === 'POST') return logout();
        if (!signedIn()) return json({ error: 'Not signed in' }, 401);
        return json([]);
      });
    const signInAgain = async () => {
      const user = userEvent.setup();
      await user.type(await screen.findByLabelText('Username'), 'alice');
      await user.type(screen.getByLabelText('Password'), 'x');
      await user.click(screen.getByRole('button', { name: 'Sign in' }));
      expect((await screen.findAllByRole('button', { name: 'Sign out' })).length).toBeGreaterThan(0);
    };

    it('keeps the user signed in and says so when the API answers 503', async () => {
      let up = false;
      const fetchMock = api(() =>
        up ? new Response(JSON.stringify({ ok: true, consentRequired: false }), { status: 200 }) : new Response('<html>bad gateway</html>', { status: 503 }),
      );
      vi.stubGlobal('fetch', fetchMock);
      const unhandled = vi.fn();
      process.on('unhandledRejection', unhandled);
      try {
        renderAt('/');
        (await screen.findAllByRole('button', { name: 'Sign out' }))[0].click();
        expect(await screen.findByRole('dialog', { name: 'You are still signed in' })).toBeTruthy();
        expect(screen.getByRole('alert').textContent).toContain('Could not sign out');
        // Still the application, not the login page.
        expect(screen.queryByLabelText('Username')).toBeNull();
        expect(screen.getAllByRole('button', { name: 'Sign out' }).length).toBeGreaterThan(0);

        // Trying again once the API is back signs out.
        up = true;
        screen.getByRole('button', { name: 'Try again' }).click();
        expect(await screen.findByLabelText('Username')).toBeTruthy();
        expect(screen.queryByRole('dialog')).toBeNull();
        await new Promise((r) => setTimeout(r, 0));
        expect(unhandled).not.toHaveBeenCalled();
      } finally {
        process.off('unhandledRejection', unhandled);
      }
    });

    it('keeps the user signed in when the request never reaches the server, and the notice can be put away', async () => {
      vi.stubGlobal(
        'fetch',
        api(() => {
          throw new TypeError('Failed to fetch');
        }),
      );
      renderAt('/');
      (await screen.findAllByRole('button', { name: 'Sign out' }))[0].click();
      expect(await screen.findByRole('dialog', { name: 'You are still signed in' })).toBeTruthy();
      screen.getByRole('button', { name: 'Stay signed in' }).click();
      await vi.waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
      expect(screen.queryByLabelText('Username')).toBeNull();
    });

    it('counts a 401 as signed out: the session was over already', async () => {
      // The session ended on the server (in another tab, say) before this sign-out.
      let over = false;
      vi.stubGlobal(
        'fetch',
        api(
          () => new Response(JSON.stringify({ error: 'Not signed in' }), { status: 401 }),
          () => !over,
        ),
      );
      renderAt('/');
      const signOut = (await screen.findAllByRole('button', { name: 'Sign out' }))[0];
      over = true;
      signOut.click();
      expect(await screen.findByLabelText('Username')).toBeTruthy();
      expect(screen.queryByRole('dialog', { name: 'You are still signed in' })).toBeNull();
    });

    // Found in review: the notice outlived the session it was about, and met the next person to sign in.
    it('does not show the notice of an earlier failed sign-out to whoever signs in next', async () => {
      let open = true;
      vi.stubGlobal(
        'fetch',
        api(
          () => new Response('<html>bad gateway</html>', { status: 502 }),
          () => open,
          () => (open = true),
        ),
      );
      renderAt('/');
      (await screen.findAllByRole('button', { name: 'Sign out' }))[0].click();
      expect(await screen.findByRole('dialog', { name: 'You are still signed in' })).toBeTruthy();
      // The session then ends on the server (it timed out); a request of the page finds that out.
      open = false;
      await portalApi.get('/api/groups').catch(() => undefined);
      expect(await screen.findByLabelText('Username')).toBeTruthy();

      await signInAgain();
      expect(screen.queryByRole('dialog', { name: 'You are still signed in' })).toBeNull();
    });

    // Found in review: any 2xx counted as signed out, also one that did not come from the API.
    it('does not take a 2xx answer that is not the API\'s for a sign-out', async () => {
      let page = true;
      let ended = false;
      vi.stubGlobal(
        'fetch',
        api(
          () => {
            if (page) return new Response('<html>Sign in to the gateway</html>', { status: 200 });
            ended = true;
            return new Response(JSON.stringify({ ok: true, consentRequired: false }), { status: 200 });
          },
          () => !ended,
        ),
      );
      renderAt('/');
      (await screen.findAllByRole('button', { name: 'Sign out' }))[0].click();
      expect(await screen.findByRole('dialog', { name: 'You are still signed in' })).toBeTruthy();
      expect(screen.getByRole('alert').textContent).toContain('did not come from the portal');
      expect(screen.queryByLabelText('Username')).toBeNull();
      // The API's own answer signs out.
      page = false;
      screen.getByRole('button', { name: 'Try again' }).click();
      expect(await screen.findByLabelText('Username')).toBeTruthy();
    });
  });

  it('confirms the sign-out when the provider sends the browser back', async () => {
    mockApi({ password: true, x509: false, x509AutoLogin: false, sso: [] });
    renderAt('/login?signed_out');
    expect(await screen.findByText(/signed out of the portal and of your organization/)).toBeTruthy();
  });
});
