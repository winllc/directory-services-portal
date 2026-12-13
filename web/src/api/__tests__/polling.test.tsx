import type { ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, renderHook, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import type { Job } from '@dsp/shared';
import { useBackgroundQuery, useJob } from '../hooks';

/*
 * A job the server no longer knows (after a restart, or evicted from the job list) answers 404:
 * the page stops asking for it (FE-02) and asks for the answer again, once (FE-06). A job's result
 * goes to the question that started it, not to whatever the page shows by the time it finishes
 * (FE-06).
 */

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
const job = (id: string, status: Job['status']): Job => ({ id, status }) as Job;
const pending = (id: string) => ({ pending: true, job: job(id, 'running') });

/** Answers by path; an array answers in turn and then repeats its last answer. Records the paths asked. */
function server(routes: Record<string, (() => Response) | (() => Response)[] | undefined>) {
  const asked: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) => {
      const path = url.split('?')[0];
      asked.push(path);
      const route = routes[path];
      if (!route) return json({ error: 'Not found' }, 404);
      if (Array.isArray(route)) return (route.length > 1 ? route.shift()! : route[0])();
      return route();
    }),
  );
  return asked;
}

function wrapper() {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const Wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={qc}>{children}</QueryClientProvider>;
  return { qc, Wrapper };
}

const count = (asked: string[], path: string) => asked.filter((p) => p === path).length;
const wait = (ms: number) => act(() => new Promise((r) => setTimeout(r, ms)));

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('job polling', () => {
  it('stops asking for a job the server no longer knows', async () => {
    const asked = server({});
    const { Wrapper } = wrapper();
    const { result } = renderHook(() => useJob('gone'), { wrapper: Wrapper });
    await waitFor(() => expect(result.current.isError).toBe(true));
    await wait(2_500);
    // Before: asked every second, for as long as the page stayed open.
    expect(count(asked, '/api/jobs/gone')).toBe(1);
  });

  it('keeps asking, more slowly, while the server is failing', async () => {
    const asked = server({ '/api/jobs/j1': [() => json({ error: 'Bad gateway' }, 502), () => json(job('j1', 'succeeded'))] });
    const { Wrapper } = wrapper();
    const { result } = renderHook(() => useJob('j1'), { wrapper: Wrapper });
    await waitFor(() => expect(result.current.isError).toBe(true));
    await waitFor(() => expect(result.current.data?.status).toBe('succeeded'), { timeout: 7_000 });
    expect(count(asked, '/api/jobs/j1')).toBe(2);
  }, 10_000);
});

describe('useBackgroundQuery', () => {
  it('asks again when its job is gone, and shows the new job\'s answer', async () => {
    const asked = server({
      '/api/answer': [() => json(pending('old')), () => json(pending('new'))],
      '/api/jobs/new': () => json(job('new', 'succeeded')),
      '/api/jobs/new/result': () => json({ result: { value: 42 } }),
      '/api/jobs/seen': () => json({}),
      '/api/jobs': () => json([]),
    });
    const { Wrapper } = wrapper();
    const { result } = renderHook(
      () => useBackgroundQuery<{ value: number }>(['answer'], () => fetch('/api/answer').then((r) => r.json())),
      { wrapper: Wrapper },
    );
    await waitFor(() => expect(result.current.data).toEqual({ value: 42 }));
    expect(count(asked, '/api/answer')).toBe(2);
    expect(count(asked, '/api/jobs/old')).toBe(1);
    expect(result.current.error).toBeNull();
  });

  it('says so, and stops, when asking again gives the same lost job', async () => {
    const asked = server({ '/api/answer': () => json(pending('old')) });
    const { Wrapper } = wrapper();
    const { result } = renderHook(
      () => useBackgroundQuery<{ value: number }>(['answer'], () => fetch('/api/answer').then((r) => r.json())),
      { wrapper: Wrapper },
    );
    await waitFor(() => expect(result.current.error?.message).toMatch(/can't be read/));
    expect(result.current.job).toBeUndefined();
    expect(result.current.isFetching).toBe(false);
    await wait(2_500);
    expect(count(asked, '/api/answer')).toBe(2);
    expect(count(asked, '/api/jobs/old')).toBe(1);
  });

  it('puts a job\'s result under the question that started it', async () => {
    let releaseB: (r: Response) => void = () => undefined;
    let jobDone = false;
    const asked = server({
      '/api/a': () => json(pending('ja')),
      '/api/jobs/ja': () => json(job('ja', jobDone ? 'succeeded' : 'running')),
      '/api/jobs/ja/result': () => json({ result: { value: 'A' } }),
      '/api/jobs/seen': () => json({}),
      '/api/jobs': () => json([]),
    });
    // B's answer arrives only when the test says so.
    const fetchB = () => new Promise<Response>((resolve) => (releaseB = resolve)).then((r) => r.json());
    const { qc, Wrapper } = wrapper();
    const { result, rerender } = renderHook(
      ({ k }: { k: string }) =>
        useBackgroundQuery<{ value: string }>([k], () => (k === 'a' ? fetch('/api/a').then((r) => r.json()) : fetchB())),
      { wrapper: Wrapper, initialProps: { k: 'a' } },
    );
    await waitFor(() => expect(result.current.job?.id).toBe('ja'));
    await waitFor(() => expect(count(asked, '/api/jobs/ja')).toBeGreaterThan(0));

    // The user moves on to B while A's job runs; then A's job finishes.
    rerender({ k: 'b' });
    jobDone = true;
    await wait(1_500);
    // Before: A's pending answer, shown while B loads, was taken for B's job, and A's result
    // was written under B.
    expect(result.current.data).toBeUndefined();
    expect(qc.getQueryData(['b'])).toBeUndefined();

    await act(async () => releaseB(json({ value: 'B' })));
    await waitFor(() => expect(result.current.data).toEqual({ value: 'B' }));

    // Back on A, its job is picked up again and its result lands under A.
    rerender({ k: 'a' });
    await waitFor(() => expect(qc.getQueryData(['a'])).toEqual({ value: 'A' }));
    expect(qc.getQueryData(['b'])).toEqual({ value: 'B' });
  });
});
