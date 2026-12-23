import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import type { Job, MetricWidget } from '@dsp/shared';
import { auditBusyDelay, useAudit, useEntries, useEvaluate, useOptionSearch } from '../hooks';
import { jobTabs } from '../../lib/jobWatch';

/*
 * Requests and computations nobody waits for any more are ended (P2-FEC-07, P2-FEP-04): each change
 * of a chart used to leave its computation running to the end, counting against the user's five and
 * announcing itself later; each change of an audit filter left a search of the history running.
 */

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
const job = (id: string, status: Job['status'] = 'running'): Job =>
  ({ id, kind: 'metrics', title: 'Chart', status, entries: 0, createdAt: '2026-12-23T00:00:00Z', seen: false }) as Job;
const widget = (attribute: string): MetricWidget => ({ title: 'By ' + attribute, definitionId: 'staff', kind: 'distribution', attribute }) as MetricWidget;

interface Call {
  path: string;
  method: string;
  body?: unknown;
  headers: Record<string, string>;
  signal?: AbortSignal | null;
}

/** A server whose answers the test gives: `answer(call)` returns a Response, a promise of one, or nothing (404). */
function server(answer: (call: Call) => Response | Promise<Response> | undefined) {
  const calls: Call[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn((url: string, init?: RequestInit) => {
      const call: Call = {
        path: url,
        method: init?.method ?? 'GET',
        body: typeof init?.body === 'string' ? JSON.parse(init.body) : undefined,
        headers: (init?.headers ?? {}) as Record<string, string>,
        signal: init?.signal,
      };
      calls.push(call);
      const r = answer(call);
      // As fetch does: a request whose signal is aborted fails with an AbortError.
      return new Promise<Response>((resolve, reject) => {
        init?.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')));
        Promise.resolve(r ?? json({ error: 'not found' }, 404)).then(resolve, reject);
      });
    }),
  );
  return calls;
}

const posted = (calls: Call[], path: string) => calls.filter((c) => c.method === 'POST' && c.path === path);
const settle = () => act(() => new Promise<void>((r) => setTimeout(r, 30)));

function client() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

function Chart({ attribute, returnTo, name = 'chart' }: { attribute: string; returnTo?: string; name?: string }) {
  const r = useEvaluate([widget(attribute)], true, returnTo);
  return <div data-testid={name}>{r.job ? `job ${r.job.id}` : r.data ? 'data' : r.error ? `error ${r.error.message}` : 'loading'}</div>;
}

afterEach(async () => {
  // Leaving a page can cancel its computation a moment later: let that reach this test's server, not the next one's.
  cleanup();
  await new Promise((r) => setTimeout(r, 20));
  vi.unstubAllGlobals();
  auditBusyDelay.ms = 1_500;
});

describe('a chart computation the user has changed', () => {
  /** Each evaluate becomes a job named after its attribute; jobs keep running. */
  const jobs = (extra?: (call: Call) => Response | Promise<Response> | undefined) =>
    server((c) => {
      const mine = extra?.(c);
      if (mine) return mine;
      if (c.path === '/api/metrics/evaluate') return json({ pending: true, job: job('j-' + (c.body as { widgets: MetricWidget[] }).widgets[0].attribute) }, 202);
      const m = /^\/api\/jobs\/([^/]+)$/.exec(c.path);
      if (m) return json(job(m[1]));
      if (c.path.endsWith('/cancel')) return json(job('x', 'cancelled'));
      if (c.path === '/api/jobs/seen') return json({});
      if (c.path === '/api/jobs') return json([]);
      return undefined;
    });

  it('is cancelled and not announced', async () => {
    const calls = jobs();
    const qc = client();
    const view = render(
      <QueryClientProvider client={qc}>
        <Chart attribute="title" returnTo="/metrics/explore?w=1" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('job j-title')).toBeInTheDocument();

    view.rerender(
      <QueryClientProvider client={qc}>
        <Chart attribute="department" returnTo="/metrics/explore?w=2" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('job j-department')).toBeInTheDocument();
    await waitFor(() => expect(posted(calls, '/api/jobs/j-title/cancel')).toHaveLength(1));
    await waitFor(() => expect(posted(calls, '/api/jobs/seen').map((c) => c.body)).toEqual([{ ids: ['j-title'] }]));
    // Background requests: they don't keep an unattended session alive.
    expect(posted(calls, '/api/jobs/j-title/cancel')[0].headers['X-DSP-Background']).toBe('1');
    // The one on screen goes on.
    expect(posted(calls, '/api/jobs/j-department/cancel')).toHaveLength(0);

    // Back to the first chart: it is asked for again, not shown as a cancelled computation.
    const before = posted(calls, '/api/metrics/evaluate').length;
    view.rerender(
      <QueryClientProvider client={qc}>
        <Chart attribute="title" returnTo="/metrics/explore?w=1" />
      </QueryClientProvider>,
    );
    await waitFor(() => expect(posted(calls, '/api/metrics/evaluate')).toHaveLength(before + 1));
    await waitFor(() => expect(posted(calls, '/api/jobs/j-department/cancel')).toHaveLength(1));
  });

  it('five quick changes leave one computation running', async () => {
    const calls = jobs();
    const qc = client();
    const at = (attribute: string) => (
      <QueryClientProvider client={qc}>
        <Chart attribute={attribute} returnTo="/metrics/explore" />
      </QueryClientProvider>
    );
    const view = render(at('a0'));
    for (let i = 1; i <= 5; i++) {
      expect(await screen.findByText(`job j-a${i - 1}`)).toBeInTheDocument();
      view.rerender(at(`a${i}`));
    }
    expect(await screen.findByText('job j-a5')).toBeInTheDocument();
    await waitFor(() => expect(calls.filter((c) => c.path.endsWith('/cancel')).map((c) => c.path).sort()).toEqual([0, 1, 2, 3, 4].map((i) => `/api/jobs/j-a${i}/cancel`)));
  });

  it('is cancelled when its answer arrives after the change', async () => {
    let release: (r: Response) => void = () => undefined;
    const calls = jobs((c) => {
      if (c.path === '/api/metrics/evaluate' && (c.body as { widgets: MetricWidget[] }).widgets[0].attribute === 'slow') {
        return new Promise<Response>((r) => (release = r));
      }
      return undefined;
    });
    const qc = client();
    const view = render(
      <QueryClientProvider client={qc}>
        <Chart attribute="slow" returnTo="/metrics/explore" />
      </QueryClientProvider>,
    );
    await waitFor(() => expect(posted(calls, '/api/metrics/evaluate')).toHaveLength(1));
    view.rerender(
      <QueryClientProvider client={qc}>
        <Chart attribute="department" returnTo="/metrics/explore" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('job j-department')).toBeInTheDocument();
    // The request itself is left to answer: only its answer names the job to cancel.
    expect(posted(calls, '/api/metrics/evaluate')[0].signal?.aborted ?? false).toBe(false);
    release(json({ pending: true, job: job('j-slow') }, 202));
    await waitFor(() => expect(posted(calls, '/api/jobs/j-slow/cancel')).toHaveLength(1));
  });

  it('goes on when the page is left, where a notification leads back to it', async () => {
    const calls = jobs();
    const view = render(
      <QueryClientProvider client={client()}>
        <Chart attribute="title" returnTo="/metrics/explore?w=1" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('job j-title')).toBeInTheDocument();
    view.unmount();
    await settle();
    expect(calls.filter((c) => c.path.endsWith('/cancel'))).toHaveLength(0);
  });

  it('is cancelled when its dialog is closed and nothing leads back to it', async () => {
    const calls = jobs();
    const view = render(
      <QueryClientProvider client={client()}>
        <Chart attribute="title" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('job j-title')).toBeInTheDocument();
    view.unmount();
    await waitFor(() => expect(posted(calls, '/api/jobs/j-title/cancel')).toHaveLength(1));
  });

  it('goes on while another part of the page still shows it', async () => {
    const calls = jobs();
    const qc = client();
    const view = render(
      <QueryClientProvider client={qc}>
        <Chart attribute="title" name="one" />
        <Chart attribute="title" name="two" />
      </QueryClientProvider>,
    );
    await waitFor(() => expect(screen.getByTestId('two')).toHaveTextContent('job j-title'));
    view.rerender(
      <QueryClientProvider client={qc}>
        <Chart attribute="title" name="one" />
      </QueryClientProvider>,
    );
    await settle();
    expect(calls.filter((c) => c.path.endsWith('/cancel'))).toHaveLength(0);
    expect(screen.getByTestId('one')).toHaveTextContent('job j-title');
  });

  it('is left alone once it has finished', async () => {
    let done = false;
    const calls = jobs((c) => {
      if (c.path === '/api/jobs/j-title') return json(job('j-title', done ? 'succeeded' : 'running'));
      if (c.path === '/api/jobs/j-title/result') return json({ result: { w: { kind: 'count', value: 3 } } });
      return undefined;
    });
    const qc = client();
    const view = render(
      <QueryClientProvider client={qc}>
        <Chart attribute="title" returnTo="/metrics/explore" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('job j-title')).toBeInTheDocument();
    done = true;
    expect(await screen.findByText('data', undefined, { timeout: 4000 })).toBeInTheDocument();
    view.rerender(
      <QueryClientProvider client={qc}>
        <Chart attribute="department" returnTo="/metrics/explore" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('job j-department')).toBeInTheDocument();
    await settle();
    expect(posted(calls, '/api/jobs/j-title/cancel')).toHaveLength(0);
  });
});

/** The browser's channel between tabs, in memory: what one end posts, the other ends of the same name get. */
class Tabs {
  static open = new Set<Tabs>();
  private listeners = new Set<(e: { data: unknown }) => void>();
  constructor(readonly name: string) {
    Tabs.open.add(this);
  }
  addEventListener(_type: string, listener: (e: { data: unknown }) => void) {
    this.listeners.add(listener);
  }
  postMessage(data: unknown) {
    for (const other of Tabs.open) {
      if (other !== this && other.name === this.name) queueMicrotask(() => other.listeners.forEach((l) => l({ data })));
    }
  }
  close() {
    Tabs.open.delete(this);
  }
}

describe('a chart computation another tab is waiting for', () => {
  // Another tab of the same person: `wants` are the jobs it shows; `heard` what it was asked.
  function otherTab(wants: string[]) {
    vi.stubGlobal('BroadcastChannel', Tabs);
    jobTabs.waitMs = 150;
    const heard: unknown[] = [];
    const tab = new Tabs('dsp-jobs');
    tab.addEventListener('message', (e) => {
      heard.push(e.data);
      const m = e.data as { type: string; id: string };
      if (m.type === 'wanted?' && wants.includes(m.id)) tab.postMessage({ type: 'wanted', id: m.id });
    });
    return { heard, tab };
  }
  const answers = (c: Call) => {
    if (c.path === '/api/metrics/evaluate') return json({ pending: true, job: job('j-' + (c.body as { widgets: MetricWidget[] }).widgets[0].attribute) }, 202);
    if (c.path.startsWith('/api/jobs/j-')) return json(job(c.path.split('/')[3]));
    return json({});
  };
  // Runs before the cleanup above: what the test leaves running is then cancelled at once, not a wait later in the next test.
  afterEach(() => {
    jobTabs.waitMs = 0;
    Tabs.open.clear();
  });

  it('is left running: the server gave both tabs the same job', async () => {
    const { heard } = otherTab(['j-title']);
    const calls = server(answers);
    const qc = client();
    const view = render(<QueryClientProvider client={qc}><Chart attribute="title" /></QueryClientProvider>);
    expect(await screen.findByText('job j-title')).toBeInTheDocument();
    view.rerender(<QueryClientProvider client={qc}><Chart attribute="department" /></QueryClientProvider>);
    expect(await screen.findByText('job j-department')).toBeInTheDocument();

    await waitFor(() => expect(heard).toContainEqual({ type: 'wanted?', id: 'j-title' }));
    // Past the wait for an answer: neither cancelled nor marked seen, which is the other tab's to do.
    await act(() => new Promise<void>((r) => setTimeout(r, 300)));
    expect(calls.filter((c) => c.path.endsWith('/cancel'))).toHaveLength(0);
    expect(posted(calls, '/api/jobs/seen')).toHaveLength(0);
  });

  it('is cancelled when no other tab says it wants it', async () => {
    const { heard } = otherTab(['j-something-else']);
    const calls = server(answers);
    const qc = client();
    const view = render(<QueryClientProvider client={qc}><Chart attribute="title" /></QueryClientProvider>);
    expect(await screen.findByText('job j-title')).toBeInTheDocument();
    view.rerender(<QueryClientProvider client={qc}><Chart attribute="department" /></QueryClientProvider>);
    expect(await screen.findByText('job j-department')).toBeInTheDocument();

    await waitFor(() => expect(posted(calls, '/api/jobs/j-title/cancel')).toHaveLength(1));
    expect(heard).toContainEqual({ type: 'wanted?', id: 'j-title' });
    await waitFor(() => expect(posted(calls, '/api/jobs/seen')).toHaveLength(1));
  });

  it('this tab says so for the job it shows, and for no other', async () => {
    const { heard, tab } = otherTab([]);
    server(answers);
    render(<QueryClientProvider client={client()}><Chart attribute="title" /></QueryClientProvider>);
    expect(await screen.findByText('job j-title')).toBeInTheDocument();

    tab.postMessage({ type: 'wanted?', id: 'j-title' });
    tab.postMessage({ type: 'wanted?', id: 'j-unknown' });
    tab.postMessage({ type: 'wanted?' });
    tab.postMessage('not a message');
    await waitFor(() => expect(heard).toContainEqual({ type: 'wanted', id: 'j-title' }));
    await settle();
    expect(heard).toEqual([{ type: 'wanted', id: 'j-title' }]);
  });
});

describe('a request the page has moved on from', () => {
  function Audit({ actor }: { actor: string }) {
    const r = useAudit({ actor, page: 1, pageSize: 50 });
    return (
      <div>
        <div data-testid="audit">{r.error ? `error ${(r.error as Error).message}` : r.data ? `total ${r.data.total}` : 'loading'}</div>
        <button onClick={() => r.refetch()}>again</button>
      </div>
    );
  }
  const auditPage = (total: number) => ({ events: [], total, page: 1, pageSize: 50, scanned: total, truncated: false, headSeq: 1, oldestSeq: 1, oldestTime: null, totalExact: true });

  it('an audit search is ended when a filter changes, and names its tab to the server', async () => {
    const calls = server((c) => (c.path.includes('actor=jo&') ? new Promise<Response>(() => undefined) : json(auditPage(7))));
    const qc = client();
    const view = render(
      <QueryClientProvider client={qc}>
        <Audit actor="jo" />
      </QueryClientProvider>,
    );
    await waitFor(() => expect(calls).toHaveLength(1));
    expect(calls[0].signal?.aborted).toBe(false);
    view.rerender(
      <QueryClientProvider client={qc}>
        <Audit actor="john" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('total 7')).toBeInTheDocument();
    expect(calls[0].signal?.aborted).toBe(true);
    // The same id on both: the server lets the newer search replace the older.
    const scope = calls[0].headers['X-DSP-Search-Scope'];
    expect(scope).toMatch(/^[A-Za-z0-9_-]{8,64}$/);
    expect(calls[1].headers['X-DSP-Search-Scope']).toBe(scope);
  });

  it('a busy audit search is asked again by itself', async () => {
    auditBusyDelay.ms = 20;
    let n = 0;
    const calls = server(() => (++n <= 2 ? json({ error: 'Other audit searches are running; try again in a moment', code: 'busy' }, 429) : json(auditPage(3))));
    render(
      <QueryClientProvider client={client()}>
        <Audit actor="jo" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('total 3')).toBeInTheDocument();
    expect(calls).toHaveLength(3);
  });

  it('a busy audit search is reported after two more tries, and other refusals at once', async () => {
    auditBusyDelay.ms = 20;
    let busy = true;
    const calls = server(() => (busy ? json({ error: 'Other audit searches are running; try again in a moment', code: 'busy' }, 429) : json({ error: 'Invalid page' }, 400)));
    const qc = client();
    const view = render(
      <QueryClientProvider client={qc}>
        <Audit actor="jo" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText(/^error Other audit searches/)).toBeInTheDocument();
    expect(calls).toHaveLength(3);
    busy = false;
    view.rerender(
      <QueryClientProvider client={qc}>
        <Audit actor="john" />
      </QueryClientProvider>,
    );
    expect(await screen.findByText('error Invalid page')).toBeInTheDocument();
    expect(calls).toHaveLength(4);
  });

  it('a type-ahead search and an entry list are ended too', async () => {
    const calls = server(() => new Promise<Response>(() => undefined));
    function Both({ q }: { q: string }) {
      useOptionSearch('staff', 'manager', q, true);
      useEntries('staff', { q, page: 1, pageSize: 25 } as never);
      return null;
    }
    const qc = client();
    const view = render(
      <QueryClientProvider client={qc}>
        <Both q="a" />
      </QueryClientProvider>,
    );
    await waitFor(() => expect(calls).toHaveLength(2));
    view.rerender(
      <QueryClientProvider client={qc}>
        <Both q="ab" />
      </QueryClientProvider>,
    );
    await waitFor(() => expect(calls).toHaveLength(4));
    expect(calls.slice(0, 2).map((c) => c.signal?.aborted)).toEqual([true, true]);
    expect(calls.slice(2).map((c) => c.signal?.aborted)).toEqual([false, false]);
  });
});
