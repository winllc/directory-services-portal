import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * P2-FEP-01: one editor per saved item. The analysis editor and the dashboard editor stay mounted
 * when only the id in the address changes (a finished run's notification leads from one analysis
 * to another; Back and Forward do the same). They used to keep the first item's settings under
 * the second one's title, and Save sent them to the second item's address.
 */

beforeAll(() => {
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  } as unknown as typeof ResizeObserver;
});

const admin = { username: 'admin', dn: 'uid=admin,dc=example,dc=com', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const features = ['directory-editor', 'metrics', 'data-analysis'].map((id) => ({ id, enabled: true }));
const names = [
  { id: 'def-1', slug: 'people', name: 'People', baseDn: 'ou=people,dc=x', mode: 'readwrite', everyoneCanRead: false },
  { id: 'def-2', slug: 'groups', name: 'Groups', baseDn: 'ou=groups,dc=x', mode: 'readwrite', everyoneCanRead: false },
];

const analyses: Record<string, Record<string, unknown>> = {
  'an-a': { id: 'an-a', name: 'Analysis A', type: 'quality', sources: [{ definitionId: 'def-1' }], quality: { formRules: true, rules: [] }, createdAt: '', updatedAt: '' },
  'an-b': {
    id: 'an-b',
    name: 'Analysis B',
    type: 'quality',
    sources: [{ definitionId: 'def-2', filter: '(objectClass=group)' }],
    quality: { formRules: false, rules: [{ attribute: 'mail', type: 'required' }] },
    createdAt: '',
    updatedAt: '',
  },
};
const chart = (id: string, title: string) => ({ id, title, definitionId: 'def-1', kind: 'count', chart: 'stat' });
const dashboards: Record<string, Record<string, unknown>> = {
  'dash-a': { id: 'dash-a', name: 'Dash A', shared: true, widgets: [], createdAt: '', updatedAt: '' },
  'dash-b': { id: 'dash-b', name: 'Dash B', shared: false, widgets: [chart('w-1', 'Headcount'), chart('w-2', 'Contractors')], createdAt: '', updatedAt: '' },
};

function server() {
  const sent: { method: string; path: string; body: Record<string, unknown> }[] = [];
  const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string, init?: RequestInit) => {
      const method = init?.method ?? 'GET';
      const path = new URL(input, 'http://localhost').pathname;
      const body = init?.body ? (JSON.parse(String(init.body)) as Record<string, unknown>) : {};
      if (method !== 'GET') sent.push({ method, path, body });
      if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
      if (path === '/api/info') return json({ mode: 'memory', connected: true, version: '1' });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
      if (path === '/api/admin/definition-names') return json(names);
      if (path === '/api/metrics/sources') return json(names.map((n) => ({ id: n.id, name: n.name, slug: n.slug, attributes: [] })));
      if (path === '/api/metrics/evaluate') return json({});

      // Analyses
      if (path === '/api/admin/analysis' && method === 'POST') {
        analyses['an-new'] = { ...body, id: 'an-new', createdAt: '', updatedAt: '' };
        return json(analyses['an-new'], 201);
      }
      if (path === '/api/admin/analysis/run') {
        return json({ pending: true, job: { id: 'job-1', type: 'analysis', title: 'Draft', status: 'running', target: { type: 'analysis-draft' }, createdAt: '' } }, 202);
      }
      if (path === '/api/jobs/job-1') {
        return json({ id: 'job-1', type: 'analysis', title: 'Draft', status: 'failed', error: 'The directory did not answer', target: { type: 'analysis-draft' }, createdAt: '' });
      }
      const an = /^\/api\/admin\/analysis\/([^/]+)$/.exec(path);
      if (an && method === 'GET') return analyses[an[1]] ? json(analyses[an[1]]) : json({ error: 'Not found' }, 404);
      if (an && method === 'PUT') return json({ ...analyses[an[1]], ...body });
      if (/^\/api\/admin\/analysis\/[^/]+\/result$/.test(path)) return new Response(null, { status: 204 });

      // Dashboards
      const dash = /^\/api\/(?:metrics|admin)\/dashboards\/([^/]+)$/.exec(path);
      if (dash && method === 'GET') return dashboards[dash[1]] ? json(dashboards[dash[1]]) : json({ error: 'Not found' }, 404);
      if (dash && method === 'PUT') return json({ ...dashboards[dash[1]], ...body });
      return json([]);
    }),
  );
  return sent;
}

/** Changes the address without leaving the page, as a notification's link or Back does. */
function Jump({ to }: { to: string[] }) {
  const navigate = useNavigate();
  const { pathname } = useLocation();
  return (
    <nav aria-label="Test links">
      <output data-testid="path">{pathname}</output>
      {to.map((t) => (
        <button key={t} type="button" onClick={() => navigate(t)}>
          go {t}
        </button>
      ))}
    </nav>
  );
}

const open = (path: string, links: string[]) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <ToastProvider>
          <AuthProvider>
            <App />
            <Jump to={links} />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

afterEach(async () => {
  cleanup();
  await new Promise((r) => setTimeout(r, 20)); // requests a closing page still makes land in this test's server
  vi.unstubAllGlobals();
  delete analyses['an-new'];
});

describe('the analysis editor', () => {
  it("shows and saves the analysis the address names, not the one opened before", async () => {
    const user = userEvent.setup();
    const sent = server();
    // B has been looked at before (its result, from the bell), so it is at hand: the address changes
    // from A to B without a moment of "Loading…" in between.
    open('/admin/analysis/an-b', ['/admin/analysis/an-a', '/admin/analysis/an-b']);
    expect(await screen.findByLabelText(/^Name/)).toHaveValue('Analysis B');
    await user.click(screen.getByRole('button', { name: 'go /admin/analysis/an-a' }));
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue('Analysis A'));

    await user.click(screen.getByRole('button', { name: 'go /admin/analysis/an-b' }));
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue('Analysis B'));
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Analysis B');
    expect(screen.getByDisplayValue('(objectClass=group)')).toBeInTheDocument();

    await user.type(document.getElementById('an-desc')!, 'weekly check');
    await user.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(sent.some((s) => s.method === 'PUT')).toBe(true));
    const put = sent.find((s) => s.method === 'PUT')!;
    expect(put.path).toBe('/api/admin/analysis/an-b');
    // B's own settings with the one change, not a copy of A.
    expect(put.body).toMatchObject({
      name: 'Analysis B',
      description: 'weekly check',
      sources: [{ definitionId: 'def-2', filter: '(objectClass=group)' }],
      quality: { formRules: false, rules: [{ attribute: 'mail', type: 'required' }] },
    });
  });

  it('goes on in the same editor when a new analysis is saved', async () => {
    const user = userEvent.setup();
    const sent = server();
    open('/admin/analysis/new', ['/admin/analysis/an-b', '/admin/analysis/new', '/admin/analysis/an-new']);
    await user.type(await screen.findByLabelText(/^Name/), 'Fresh');
    // A run of the unsaved draft, which fails: the page says so.
    await user.click(screen.getByRole('button', { name: /^Run/ }));
    expect(await screen.findByText('The directory did not answer')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(screen.getByTestId('path')).toHaveTextContent('/admin/analysis/an-new'));
    expect(sent.find((s) => s.method === 'POST' && s.path === '/api/admin/analysis')?.body).toMatchObject({ name: 'Fresh' });
    // Still the editor that ran the draft: what it was showing is still there, under the saved name.
    expect(screen.getByText('The directory did not answer')).toBeInTheDocument();
    expect(screen.getByLabelText(/^Name/)).toHaveValue('Fresh');
    await waitFor(() => expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Fresh'));

    // From there to another analysis, and to a new one: each starts clean.
    await user.click(screen.getByRole('button', { name: 'go /admin/analysis/an-b' }));
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue('Analysis B'));
    expect(screen.queryByText('The directory did not answer')).toBeNull();
    await user.click(screen.getByRole('button', { name: 'go /admin/analysis/new' }));
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue(''));
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('New quality check');

    // From this second draft to the analysis created before (a notification's link): that
    // analysis in its own editor. Only the step right after saving goes on in the draft's.
    await user.type(screen.getByLabelText(/^Name/), 'Scratch');
    await user.click(screen.getByRole('button', { name: 'go /admin/analysis/an-new' }));
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue('Fresh'));
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Fresh');
  });
});

describe('the dashboard editor', () => {
  it("shows and saves the dashboard the address names, not the one opened before", async () => {
    const user = userEvent.setup();
    const sent = server();
    // B is at hand (see above): no "Loading…" between the two editors.
    open('/metrics/dashboards/dash-b/edit', ['/metrics/dashboards/dash-a/edit', '/metrics/dashboards/dash-b/edit']);
    expect(await screen.findByLabelText(/^Name/)).toHaveValue('Dash B');
    await user.click(screen.getByRole('button', { name: 'go /metrics/dashboards/dash-a/edit' }));
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue('Dash A'));
    expect(screen.getByRole('heading', { name: 'Charts (0)' })).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'go /metrics/dashboards/dash-b/edit' }));
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue('Dash B'));
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Edit Dash B');
    expect(screen.getByRole('heading', { name: 'Charts (2)' })).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(sent.some((s) => s.method === 'PUT')).toBe(true));
    const put = sent.find((s) => s.method === 'PUT')!;
    expect(put.path).toBe('/api/admin/dashboards/dash-b');
    // Still for administrators only, with its two charts: before, A's sharing and no charts.
    expect(put.body).toMatchObject({ name: 'Dash B', shared: false });
    expect((put.body.widgets as { title: string }[]).map((w) => w.title)).toEqual(['Headcount', 'Contractors']);
  });
});
