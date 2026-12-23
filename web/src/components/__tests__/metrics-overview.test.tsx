import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import type { Job } from '@dsp/shared';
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
