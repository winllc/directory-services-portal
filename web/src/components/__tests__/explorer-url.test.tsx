import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, Route, Routes, useLocation, useNavigate } from 'react-router-dom';
import type { MetricSource, MetricWidget } from '@dsp/shared';
import { AuthProvider, RequireAuth } from '../../lib/auth';
import { ExplorerPage } from '../../pages/metrics/ExplorerPage';
import { decodeWidget, encodeWidget } from '../metrics/widgets';
import { ToastProvider } from '../ui';

/*
 * P2-FEP-11: the explorer read the chart in the address (?w=) only when it opened. A link to
 * another chart followed while it was open (the "View" link of a chart that became ready), or Back
 * and Forward, changed the address; the page kept its chart and wrote it back over the address.
 */

const staff: MetricSource = {
  id: 'def-staff',
  name: 'Staff',
  slug: 'staff',
  attributes: [
    { attribute: 'department', label: 'Department', source: 'form', multiValued: false, widget: 'dropdown' },
    { attribute: 'title', label: 'Job title', source: 'form', multiValued: false },
  ],
};
const chart = (title: string, attribute: string): MetricWidget => ({ title, definitionId: 'def-staff', kind: 'distribution', attribute, chart: 'bar', width: 'half' });
const BY_DEPARTMENT = encodeWidget(chart('People by department', 'department'));
const BY_TITLE = encodeWidget(chart('People by job title', 'title'));

function server() {
  const evaluated: string[] = [];
  const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init?: RequestInit) => {
      const path = url.split('?')[0];
      if (path === '/api/auth/me') {
        return json({ user: { username: 'erin', dn: 'uid=erin,dc=example,dc=com', displayName: 'Erin', groups: [], isAdmin: false, authMethod: 'password' }, consentRequired: false });
      }
      if (path === '/api/metrics/sources') return json([staff]);
      if (path === '/api/metrics/evaluate') {
        const { widgets } = JSON.parse(String(init?.body)) as { widgets: MetricWidget[] };
        evaluated.push(widgets[0].title);
        return json({ explore: { result: { kind: 'distribution', total: 0, buckets: [], truncated: false, sampled: false } } });
      }
      return json([]);
    }),
  );
  return { evaluated };
}

/** The address, and the ways it changes from outside the page. */
function Nav() {
  const location = useLocation();
  const navigate = useNavigate();
  return (
    <>
      <div data-testid="url">{location.pathname + location.search}</div>
      <button onClick={() => navigate(`/metrics/explore?w=${BY_TITLE}`)}>view-by-title</button>
      <button onClick={() => navigate('/metrics/explore')}>explore</button>
      <button onClick={() => navigate(-1)}>back</button>
    </>
  );
}

const open = (path: string) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <ToastProvider>
          <AuthProvider>
            <RequireAuth>
              <Nav />
              <Routes>
                <Route path="/metrics/explore" element={<ExplorerPage />} />
              </Routes>
            </RequireAuth>
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

/** Past the wait after a change of the chart (400 ms), after which the page writes the address. */
const settle = () => act(() => new Promise<void>((r) => setTimeout(r, 500)));
const title = () => screen.getByLabelText(/^Title/) as HTMLInputElement;
const shown = () => decodeWidget(new URLSearchParams(screen.getByTestId('url').textContent!.split('?')[1]).get('w'))?.title;

afterEach(() => vi.unstubAllGlobals());

describe('the explorer and the chart in the address', () => {
  it('shows the chart of a link followed while it is open, and of Back', async () => {
    const api = server();
    open(`/metrics/explore?w=${BY_DEPARTMENT}`);
    await screen.findByLabelText(/^Title/);
    expect(title().value).toBe('People by department');
    await settle();

    fireEvent.click(screen.getByText('view-by-title'));
    expect(title().value).toBe('People by job title');
    await settle();
    // The address still has the chart of the link, and that chart was computed.
    expect(shown()).toBe('People by job title');
    expect(title().value).toBe('People by job title');
    expect(api.evaluated.at(-1)).toBe('People by job title');

    fireEvent.click(screen.getByText('back'));
    expect(title().value).toBe('People by department');
    await settle();
    expect(shown()).toBe('People by department');
  });

  it('keeps writing its own chart to the address', async () => {
    server();
    open(`/metrics/explore?w=${BY_DEPARTMENT}`);
    await screen.findByLabelText(/^Title/);
    fireEvent.change(title(), { target: { value: 'Departments' } });
    await settle();
    expect(shown()).toBe('Departments');

    // An address without a chart (the menu's link to the explorer): the page keeps its chart and puts it there.
    fireEvent.click(screen.getByText('explore'));
    await settle();
    expect(title().value).toBe('Departments');
    expect(shown()).toBe('Departments');
  });
});
