import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * P2-FEP-09: a request that failed is shown as a failure. On these pages it read as "nothing here"
 * ("No groups to join", "No requests", "Dashboard not found", "No deliveries yet", …), so an outage
 * looked like missing data. And a member list whose last page emptied said "This group has no
 * members." above "Page 3 of 2".
 */

const B = 'dc=example,dc=com';
const ENGINEERING = `cn=engineering,ou=groups,${B}`;
const admin = { username: 'admin', dn: `uid=admin,${B}`, displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const features = ['directory-editor', 'self-service-profile', 'form-builder', 'metrics', 'data-analysis', 'audit-log'].map((id) => ({ id, enabled: true }));
const hook = { id: 'w1', name: 'Ticketing', url: 'https://hooks.example.com/dsp', events: ['entry.changed'], definitionIds: [], enabled: true, createdBy: 'admin', createdAt: '2026-10-01T00:00:00Z', updatedAt: '2026-10-01T00:00:00Z' };
const group = {
  group: { definitionId: 'def-groups', definitionName: 'Groups', dn: ENGINEERING, name: 'engineering', member: true, owner: true, canManage: true, requestable: true, open: false },
  owners: [],
  moreOwners: false,
  memberCount: 51,
  memberAttribute: 'member',
  requireReason: false,
  allowLeave: true,
  pendingRequests: 0,
  canManageOwners: false,
  canDelete: false,
};
const member = (n: number) => ({ value: `uid=m${n},ou=people,${B}`, name: `Member ${n}`, dn: `uid=m${n},ou=people,${B}`, until: null });

const DOWN = 'The directory did not answer in time';
type Answer = { status: number; body: unknown } | ((url: URL, init?: RequestInit) => { status: number; body: unknown });
const down: Answer = { status: 503, body: { error: DOWN } };
const gone: Answer = { status: 404, body: { error: 'Not found' } };

/** A fake API: what the test gives per path (with the query string, or without it), else answers that leave every list empty. */
function server(answers: Record<string, Answer> = {}) {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string, init?: RequestInit) => {
      const url = new URL(input, 'http://localhost');
      const given = answers[url.pathname + url.search] ?? answers[url.pathname];
      const fixed = (): { status: number; body: unknown } => {
        switch (url.pathname) {
          case '/api/auth/me':
            return { status: 200, body: { user: admin, consentRequired: false } };
          case '/api/info':
            return { status: 200, body: { mode: 'memory', connected: true, version: '1' } };
          case '/api/license':
            return { status: 200, body: { mode: 'FULL', state: 'VALID', message: '', evaluation: false, features } };
          case '/api/groups/directories':
            return { status: 200, body: [{ id: 'def-groups', name: 'Groups', slug: 'groups', requireReason: true, allowLeave: true }] };
          case '/api/groups/requests/summary':
            return { status: 200, body: { toReview: 0, myPending: 0 } };
          case '/api/groups/def-groups/group':
            return { status: 200, body: group };
          case '/api/groups/def-groups/group/history':
            return { status: 200, body: { items: [], total: 0, page: 1, pageSize: 20 } };
          case '/api/admin/webhooks':
            return { status: 200, body: [hook] };
          case '/api/admin/webhooks/settings':
            return { status: 200, body: { enabled: true, eventTypes: ['entry.changed'], allowedHosts: [], maxAttempts: 8 } };
          case '/api/admin/api-tokens/settings':
            return { status: 200, body: { scopes: [], maxTokenDays: 365, defaultRateLimitPerMinute: 120 } };
          default:
            return { status: 200, body: [] };
        }
      };
      const r = typeof given === 'function' ? given(url, init) : (given ?? fixed());
      return new Response(JSON.stringify(r.body), { status: r.status });
    }),
  );
}

const renderAt = (path: string) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <ToastProvider>
          <AuthProvider>
            <App />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

/** The page shows why the request failed, and none of the "nothing here" texts. */
async function showsTheFailure(...notShown: (string | RegExp)[]) {
  expect(await screen.findByText(DOWN)).toBeInTheDocument();
  expect(screen.getByText(DOWN).closest('[role="alert"]')).not.toBeNull();
  for (const text of notShown) expect(screen.queryByText(text)).not.toBeInTheDocument();
}

afterEach(() => vi.unstubAllGlobals());

describe('group access, when a list cannot be read', () => {
  it('the group directories: not "No groups to join"', async () => {
    server({ '/api/groups/directories': down });
    renderAt('/groups');
    await showsTheFailure('No groups to join');
  });

  it('with no group directory, it still says "No groups to join"', async () => {
    server({ '/api/groups/directories': { status: 200, body: [] } });
    renderAt('/groups');
    expect(await screen.findByText('No groups to join')).toBeInTheDocument();
  });

  it("one's groups: not \"You aren't in any group yet\"", async () => {
    server({ '/api/groups/mine': down });
    renderAt('/groups?tab=mine');
    await showsTheFailure("You aren't in any group yet");
  });

  it("one's requests: not \"No requests\"", async () => {
    server({ '/api/groups/requests?scope=mine': down });
    renderAt('/groups?tab=requests');
    await showsTheFailure('No requests');
  });

  it('the requests to review: not "Nothing to review"', async () => {
    server({ '/api/groups/requests?scope=review': down });
    renderAt('/groups?tab=review');
    await showsTheFailure('Nothing to review');
  });

  it('the decided requests: the error under an empty queue', async () => {
    server({ '/api/groups/requests?scope=decided': down });
    renderAt('/groups?tab=review');
    await showsTheFailure();
    expect(screen.getByText('Nothing to review')).toBeInTheDocument();
  });
});

describe('an editor or a result whose request failed', () => {
  it('a directory definition: the error, and "Definition not found" only for a list without it', async () => {
    server({ '/api/admin/definitions': down });
    const first = renderAt('/admin/definitions/def-staff');
    await showsTheFailure('Definition not found');
    first.unmount();

    server();
    renderAt('/admin/definitions/def-staff');
    expect(await screen.findByText('Definition not found')).toBeInTheDocument();
  });

  it('an analysis: the error, and "Analysis not found" only when the server says so', async () => {
    server({ '/api/admin/analysis/an-1': down });
    const first = renderAt('/admin/analysis/an-1');
    await showsTheFailure('Analysis not found');
    first.unmount();

    server({ '/api/admin/analysis/an-1': gone });
    renderAt('/admin/analysis/an-1');
    expect(await screen.findByText('Analysis not found')).toBeInTheDocument();
  });

  it("an unsaved analysis's result: the error, and \"Result not available\" only when the server says so", async () => {
    server({ '/api/jobs/job-1': down });
    const first = renderAt('/admin/analysis/results/job-1');
    await showsTheFailure('Result not available');
    first.unmount();

    server({ '/api/jobs/job-1': gone });
    renderAt('/admin/analysis/results/job-1');
    expect(await screen.findByText('Result not available')).toBeInTheDocument();
  });

  it('a dashboard: the error, and "Dashboard not found" only when the server says so', async () => {
    server({ '/api/metrics/dashboards/d1': down });
    const first = renderAt('/metrics/dashboards/d1');
    await showsTheFailure('Dashboard not found');
    first.unmount();

    server({ '/api/metrics/dashboards/d1': gone });
    renderAt('/metrics/dashboards/d1');
    expect(await screen.findByText('Dashboard not found')).toBeInTheDocument();
  });

  it("a dashboard's editor: the error, and \"Dashboard not found\" only when the server says so", async () => {
    server({ '/api/metrics/dashboards/d1': down });
    const first = renderAt('/metrics/dashboards/d1/edit');
    await showsTheFailure('Dashboard not found');
    first.unmount();

    server({ '/api/metrics/dashboards/d1': gone });
    renderAt('/metrics/dashboards/d1/edit');
    expect(await screen.findByText('Dashboard not found')).toBeInTheDocument();
  });

  it("a webhook's deliveries: not \"No deliveries yet\"", async () => {
    server({ '/api/admin/webhooks/w1/deliveries': down });
    renderAt('/admin/integrations');
    await userEvent.click(await screen.findByRole('tab', { name: 'Webhooks' }));
    await userEvent.click(await screen.findByText('Deliveries'));
    await showsTheFailure(/No deliveries yet/);
  });
});

describe("a group's members, when the last page empties", () => {
  it('goes to the page that is now the last', async () => {
    // 51 members on three pages of 25; removing the one on page 3 leaves two pages.
    let total = 51;
    const pagesAsked: number[] = [];
    server({
      '/api/groups/def-groups/members': (url, init) => {
        if (init?.method === 'POST') {
          total = 50;
          return { status: 200, body: { dn: ENGINEERING, attribute: 'member', added: [], removed: [member(51).value], partial: false } };
        }
        const page = Number(url.searchParams.get('page') ?? 1);
        pagesAsked.push(page);
        const items = Array.from({ length: total }, (_, i) => member(i + 1)).slice((page - 1) * 25, page * 25);
        return { status: 200, body: { items, total, page, pageSize: 25, partial: false } };
      },
    });
    renderAt(`/groups/def-groups/group?dn=${encodeURIComponent(ENGINEERING)}`);
    const members = (await screen.findByRole('heading', { name: /^Members/ })).closest('.card') as HTMLElement;
    await within(members).findByText('Member 1');
    await userEvent.click(within(members).getByRole('button', { name: /Next/ }));
    await within(members).findByText('Page 2 of 3');
    await userEvent.click(within(members).getByRole('button', { name: /Next/ }));
    await within(members).findByText('Member 51');

    await userEvent.click(within(members).getByRole('button', { name: 'Remove Member 51' }));
    await userEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Remove' }));

    expect(await within(members).findByText('Page 2 of 2')).toBeInTheDocument();
    expect(await within(members).findByText('Member 50')).toBeInTheDocument();
    expect(within(members).queryByText('This group has no members.')).not.toBeInTheDocument();
    await waitFor(() => expect(pagesAsked.at(-1)).toBe(2));
  });
});
