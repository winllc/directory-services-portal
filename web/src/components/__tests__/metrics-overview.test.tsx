import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import type { Job } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { OverviewPage } from '../../pages/metrics/OverviewPage';
import { ToastProvider } from '../ui';

/*
 * P2-FEP-08: a directory's metrics overview opened by a link or a reload, while the list of
 * directories is counted in the background (the server answers 202 with a job) or cannot be read.
 * The page said "Directory not found. It doesn't exist, or you don't have access to it."
 */

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
const job = (status: Job['status']): Job => ({ id: 'job-1', kind: 'metrics', title: 'Directory sizes', status, entries: 1200, createdAt: '2026-12-23T00:00:00Z', seen: false }) as Job;
const staff = { id: 'def-staff', name: 'Staff', slug: 'staff', count: 12, truncated: false };

/** The API, with the answers to the summary and to its job given by the test. */
function server(summary: () => Response, jobStatus: () => Job['status'] = () => 'running') {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string) => {
      const path = new URL(input, 'http://localhost').pathname;
      if (path === '/api/metrics/summary') return summary();
      if (path === '/api/jobs/job-1') return json(job(jobStatus()));
      if (path === '/api/jobs/job-1/result') return json({ job: job('succeeded'), result: [staff] });
      if (path === '/api/metrics/overview/def-staff') return json({ definition: { id: 'def-staff', name: 'Staff' }, widgets: [], results: {} });
      return json([]);
    }),
  );
}

const open = (slug: string) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[`/metrics/directories/${slug}`]}>
        <ToastProvider>
          <Routes>
            <Route path="/metrics/directories/:slug" element={<OverviewPage />} />
          </Routes>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

afterEach(async () => {
  cleanup();
  await new Promise((r) => setTimeout(r, 20)); // requests a closing page still makes land in this test's server
  vi.unstubAllGlobals();
});

describe("a directory's metrics overview", () => {
  it('shows the progress of the count, not "Directory not found", and then the overview', async () => {
    let status: Job['status'] = 'running';
    server(
      () => json({ pending: true, job: job('running') }, 202),
      () => status,
    );
    open('staff');
    expect(await screen.findByText('Counting entries')).toBeInTheDocument();
    expect(screen.queryByText('Directory not found')).not.toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Metrics' })).toBeInTheDocument();

    // The count ends (the job is asked about once a second): the overview of the directory.
    status = 'succeeded';
    expect(await screen.findByRole('heading', { name: 'Staff overview' }, { timeout: 4000 })).toBeInTheDocument();
    expect(screen.queryByText('Directory not found')).not.toBeInTheDocument();
  }, 10_000);

  it('shows why the list of directories could not be read', async () => {
    server(() => json({ error: 'The directory did not answer in time' }, 503));
    open('staff');
    expect(await screen.findByRole('alert')).toHaveTextContent('The directory did not answer in time');
    expect(screen.queryByText('Directory not found')).not.toBeInTheDocument();
  });

  it('says "Directory not found" for a directory that is not in the list', async () => {
    server(() => json([staff]));
    open('nowhere');
    expect(await screen.findByText('Directory not found')).toBeInTheDocument();
    await act(async () => {});
  });
});

/*
 * P2-FEP-18: from one directory's overview to another's (the page's own drop down, Back, Forward)
 * the page stayed the same one, and the error of a refresh that had failed for the first directory
 * stood above the second one's charts.
 */
describe('the overview of one directory and then of another', () => {
  it('does not show the first one\'s failed refresh over the second', async () => {
    const admin = { username: 'admin', dn: 'uid=admin,dc=x', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
    const partners = { id: 'def-partners', name: 'Partners', slug: 'partners', count: 3, truncated: false };
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string) => {
        const url = new URL(input, 'http://localhost');
        const path = url.pathname;
        if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
        if (path === '/api/info') return json({ mode: 'memory', connected: true, version: '1' });
        if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features: [{ id: 'metrics', enabled: true }] });
        if (path === '/api/metrics/summary') return json([staff, partners]);
        const overview = /^\/api\/metrics\/overview\/(def-\w+)$/.exec(path);
        if (overview && url.searchParams.get('refresh')) return json({ error: 'The directory did not answer' }, 502);
        if (overview) return json({ definition: { id: overview[1], name: overview[1] === 'def-staff' ? 'Staff' : 'Partners' }, widgets: [], results: {} });
        return json([]);
      }),
    );
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/metrics/directories/staff']}>
          <ToastProvider>
            <AuthProvider>
              <App />
            </AuthProvider>
          </ToastProvider>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    expect(await screen.findByRole('heading', { name: 'Staff overview' })).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    expect(await screen.findByText('The directory did not answer')).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText('Directory'), { target: { value: 'partners' } });
    expect(await screen.findByRole('heading', { name: 'Partners overview' })).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByText('The directory did not answer')).not.toBeInTheDocument());
  });
});
