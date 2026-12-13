import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import type { MetricWidget } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * FE-14: the dashboard editor's preview is asked for again only when what a chart counts changes.
 * Before, its request was keyed by the whole list of charts, so moving a chart up or down computed
 * every chart again.
 */

beforeAll(() => {
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  } as unknown as typeof ResizeObserver;
});

const admin = { username: 'admin', dn: 'uid=admin,dc=example,dc=com', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const features = ['directory-editor', 'metrics'].map((id) => ({ id, enabled: true }));

const chart = (id: string, title: string, filter: string): MetricWidget => ({ id, title, definitionId: 'def-staff', kind: 'count', filter, chart: 'stat' });
const widgets = [chart('w-a', 'Alpha', '(ou=a)'), chart('w-b', 'Bravo', '(ou=b)'), chart('w-c', 'Charlie', '(ou=c)')];
const dashboard = { id: 'dash-1', name: 'People', shared: true, widgets, createdAt: '', updatedAt: '' };

function server() {
  const evaluated: string[][] = [];
  const json = (body: unknown) => new Response(JSON.stringify(body), { status: 200 });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string, init?: RequestInit) => {
      const path = new URL(input, 'http://localhost').pathname;
      if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
      if (path === '/api/info') return json({ mode: 'memory', connected: true, version: '1' });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
      if (path === '/api/metrics/sources') return json([{ id: 'def-staff', name: 'Staff', slug: 'staff', attributes: [] }]);
      if (path === '/api/metrics/dashboards/dash-1') return json(dashboard);
      if (path === '/api/metrics/evaluate') {
        const body = JSON.parse(String(init?.body)) as { widgets: MetricWidget[] };
        evaluated.push(body.widgets.map((w) => w.id!));
        // Each chart's count is its position in the request plus 10: the same for every request.
        const results = Object.fromEntries(
          body.widgets.map((w) => [w.id, { result: { kind: 'count', total: 10 + widgets.findIndex((x) => x.id === w.id), truncated: false, computedAt: '2026-12-01T00:00:00Z' } }]),
        );
        return json(results);
      }
      return json([]);
    }),
  );
  return evaluated;
}

const renderEditor = () =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={['/metrics/dashboards/dash-1/edit']}>
        <ToastProvider>
          <AuthProvider>
            <App />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

const titles = () => screen.getAllByRole('heading', { level: 2 }).map((h) => h.textContent).filter((t) => ['Alpha', 'Bravo', 'Charlie', 'Alpha (copy)'].includes(t ?? ''));
const settle = () => new Promise((r) => setTimeout(r, 700)); // past the editor's 300 ms debounce

afterEach(() => vi.unstubAllGlobals());

describe('the dashboard editor preview', () => {
  it('is not asked for again when charts are only moved', async () => {
    const evaluated = server();
    const user = userEvent.setup();
    renderEditor();
    await waitFor(() => expect(evaluated).toHaveLength(1));
    await screen.findByText('12');
    expect(titles()).toEqual(['Alpha', 'Bravo', 'Charlie']);

    // Moving charts: the order changes, the results stay, nothing is computed again.
    await user.click(screen.getAllByRole('button', { name: 'Move later' })[0]);
    await user.click(screen.getAllByRole('button', { name: 'Move earlier' })[2]);
    expect(titles()).toEqual(['Bravo', 'Charlie', 'Alpha']);
    await settle();
    expect(evaluated).toHaveLength(1);
    expect(screen.getByText('10')).toBeInTheDocument();
    expect(screen.getByText('12')).toBeInTheDocument();

    // A new chart is a change in what is counted: the preview is asked for again, once.
    await user.click(screen.getAllByRole('button', { name: 'Duplicate' })[2]);
    await waitFor(() => expect(evaluated).toHaveLength(2));
    expect(evaluated[1]).toHaveLength(4);
    await settle();
    expect(evaluated).toHaveLength(2);
  });
});
