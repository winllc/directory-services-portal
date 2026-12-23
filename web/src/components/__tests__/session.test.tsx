import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { App } from '../../App';
import { AuthProvider, useAuth } from '../../lib/auth';
import { ToastProvider } from '../ui';
import { api } from '../../api/client';

const alice = { username: 'alice', dn: 'uid=alice,dc=x', displayName: 'Alice Anderson', groups: [], isAdmin: false, authMethod: 'password' };

afterEach(() => vi.unstubAllGlobals());

describe('session controls', () => {
  it('marks polling as background, so it does not keep an unattended session alive', async () => {
    const fetchMock = vi.fn(async () => new Response('[]', { status: 200 }));
    vi.stubGlobal('fetch', fetchMock);
    await api.get('/api/jobs', { background: true });
    await api.get('/api/definitions');
    const headers = fetchMock.mock.calls.map((c) => (c as unknown as [string, RequestInit])[1].headers as Record<string, string>);
    expect(headers[0]['X-DSP-Background']).toBe('1');
    expect(headers[1]['X-DSP-Background']).toBeUndefined();
  });

  it('explains on the login page that the session timed out', async () => {
    let signedIn = true;
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string) => {
        const path = url.split('?')[0];
        const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
        if (path === '/api/auth/me') return json({ user: signedIn ? alice : null, consentRequired: false });
        if (path === '/api/info') return json({ mode: 'memory', connected: true, version: '1' });
        if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features: [] });
        // The first API call after the timeout: the session is gone.
        signedIn = false;
        return json({ error: 'Your session timed out after a period of inactivity. Sign in again.', code: 'session_expired' }, 401);
      }),
    );
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/']}>
          <ToastProvider>
            <AuthProvider>
              <App />
            </AuthProvider>
          </ToastProvider>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    expect(await screen.findByText('Your session timed out after a period of inactivity. Sign in again.')).toBeInTheDocument();
    expect(screen.getByLabelText('Username')).toBeInTheDocument();
  });

  // P2-FEC-13: each 401 used to run the whole "session gone" handling, with its own /api/auth/me.
  it('asks once who is signed in when several requests are answered 401 at once', async () => {
    let signedIn = true;
    const checks: ((r: Response) => void)[] = [];
    const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
    vi.stubGlobal(
      'fetch',
      vi.fn((url: string) => {
        if (url !== '/api/auth/me') return Promise.resolve(json({ error: 'Not signed in' }, 401));
        // The first check answers at once; the later ones when the test says so, as over a network.
        if (signedIn) return Promise.resolve(json({ user: alice, consentRequired: false }));
        return new Promise<Response>((resolve) => checks.push(resolve));
      }),
    );
    function Who() {
      const { user, loading } = useAuth();
      return <div data-testid="who">{loading ? 'loading' : (user?.username ?? 'nobody')}</div>;
    }
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter>
          <AuthProvider>
            <Who />
          </AuthProvider>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    await waitFor(() => expect(screen.getByTestId('who')).toHaveTextContent('alice'));

    // The session ends; the page's three requests are each answered 401.
    signedIn = false;
    await act(async () => {
      await Promise.allSettled([api.get('/api/definitions'), api.get('/api/me/entries'), api.get('/api/jobs', { background: true })]);
    });
    expect(screen.getByTestId('who')).toHaveTextContent('nobody');
    // Before: three checks, one per answer.
    expect(checks).toHaveLength(1);

    // Once that check is answered, a later 401 is another ended session and is looked into again.
    await act(async () => checks[0](json({ user: null, consentRequired: false })));
    await act(async () => {
      await Promise.allSettled([api.get('/api/definitions')]);
    });
    expect(checks).toHaveLength(2);
    await act(async () => checks[1](json({ user: null, consentRequired: false })));
  });
});
