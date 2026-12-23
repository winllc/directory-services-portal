import type { ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, renderHook, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { useAnalysisMutations, useAnalysisResult } from '../hooks';

/*
 * P2-FEP-18: saving an analysis makes its stored result one "from an older version". The save
 * refreshed the analysis but not its result, so the page said so only after a reload.
 */

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

afterEach(() => vi.unstubAllGlobals());

describe('saving an analysis', () => {
  it('asks for its latest result again', async () => {
    let saved = false;
    const input = { name: 'Staff quality', type: 'quality' as const, sources: [{ definitionId: 'def-staff' }] };
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string, init?: RequestInit) => {
        if (init?.method === 'PUT') {
          saved = true;
          return json({ ...input, id: 'an-1', createdAt: '', updatedAt: '' });
        }
        if (url === '/api/admin/analysis/an-1/result') return json({ result: { ranAt: '2026-12-01T00:00:00Z' }, stale: saved });
        return json([]);
      }),
    );
    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={qc}>{children}</QueryClientProvider>;
    const { result } = renderHook(() => ({ latest: useAnalysisResult('an-1'), change: useAnalysisMutations() }), { wrapper });
    await waitFor(() => expect(result.current.latest.data?.stale).toBe(false));

    await act(() => result.current.change.update.mutateAsync({ id: 'an-1', ...input }));
    await waitFor(() => expect(result.current.latest.data?.stale).toBe(true));
  });
});
