import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { App } from '../../App';
import { api, ApiError } from '../../api/client';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * P2-FEC-14: an answer that is not the API's, and a failure outside the pages. A 2xx whose body is
 * not JSON (a gateway's sign-in page in front of the API) was handed on as data: the bell called
 * `filter` on a page of HTML. The bell, the menu and the banners are outside every page's error
 * boundary, so the whole app went away and left a blank page.
 */

const admin = { username: 'admin', dn: 'uid=admin,dc=example,dc=com', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const features = ['directory-editor', 'self-service-profile'].map((id) => ({ id, enabled: true }));
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

/** The API, with the answer to /api/jobs given by the test. */
function server(jobs: () => Response) {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string) => {
      const path = new URL(input, 'http://localhost').pathname;
      if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
      if (path === '/api/info') return json({ mode: 'memory', connected: true, version: '1' });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
      if (path === '/api/groups/requests/summary') return json({ toReview: 0, myPending: 0 });
      if (path === '/api/jobs') return jobs();
      return json([]);
    }),
  );
}

const open = () =>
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

const gatewayPage = () => new Response('<html><body>Sign in to the gateway</body></html>', { status: 200, headers: { 'Content-Type': 'text/html' } });

beforeEach(() => {
  // React reports what a boundary caught.
  vi.spyOn(console, 'error').mockImplementation(() => {});
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('a 2xx answer that is not JSON', () => {
  it('is an error for the caller, not data', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => gatewayPage()));
    const failure = await api.get('/api/jobs').catch((e: unknown) => e);
    expect(failure).toBeInstanceOf(ApiError);
    expect((failure as ApiError).message).toBe('Unexpected answer from the server');
    expect((failure as ApiError).status).toBe(200);
  });

  it('leaves an answer without a body as it was', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 200 })));
    await expect(api.post('/api/jobs/seen', { ids: [] })).resolves.toBeUndefined();
  });

  it('from /api/jobs leaves the layout in place and the list of background tasks empty', async () => {
    const user = userEvent.setup();
    server(gatewayPage);
    open();
    expect(await screen.findByRole('heading', { name: 'Welcome, Ada' })).toBeInTheDocument();
    const bell = screen.getByRole('button', { name: 'Background tasks' });
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url]) => url === '/api/jobs')).toBe(true));
    // Before: the page of HTML was the list, and the bell failed on it.
    await user.click(bell);
    expect(screen.getByText(/Analyses and large metrics run here/)).toBeInTheDocument();
    expect(screen.getByRole('navigation')).toBeInTheDocument();
    expect(screen.queryByText('Something went wrong on this page')).not.toBeInTheDocument();
  });
});

describe('a failure outside the pages', () => {
  it('shows the reload message instead of a blank page', async () => {
    // JSON, but not a list of jobs: the bell fails while it renders.
    server(() => json({ jobs: 'none' }));
    open();
    expect(await screen.findByText('Something went wrong on this page')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Reload' })).toBeInTheDocument();
    expect(screen.getByRole('main')).toHaveTextContent('Reload to try again.');
  });
});
