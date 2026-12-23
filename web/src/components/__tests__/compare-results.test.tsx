import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import type { AnalysisResult, CompareRow } from '@dsp/shared';
import { CompareResults } from '../analysis/CompareResults';
import { ToastProvider } from '../ui';

// P2-JOB-04: a key not found among the entries read of a source larger than the scan limit is not
// known to be missing. The page said "not present" for it, and nothing said how many keys were left out.
const result = (warnings?: string[], unchecked?: number): AnalysisResult => ({
  type: 'compare',
  ranAt: '2026-12-23T10:00:00Z',
  durationMs: 12,
  warnings,
  compare: {
    sources: [
      { label: 'First', definitionId: 'd1', definitionName: 'First', entries: 3, truncated: false, keyed: 3, missingKey: 0, duplicateKeys: 0 },
      { label: 'Second', definitionId: 'd2', definitionName: 'Second', entries: 2, truncated: false, keyed: 2, missingKey: 0, duplicateKeys: 0 },
      { label: 'Third', definitionId: 'd3', definitionName: 'Third', entries: 5, truncated: true, keyed: 5, missingKey: 0, duplicateKeys: 0 },
    ],
    summary: { keys: 9, inAll: 2, identical: 2, different: 0, partial: 4, onlyIn: [0, 0, 3], duplicates: 0, unchecked },
    attributes: [],
    rowCount: 1,
    rowsTruncated: false,
  },
});

const zed: CompareRow = { key: 'zed', status: 'missing', present: [true, false, false], dns: [['cn=zed,ou=first,dc=x'], null, null] };

function show(r: AnalysisResult) {
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => new Response(JSON.stringify({ items: [zed], total: 1, page: 1, pageSize: 50, listed: 1 }), { status: 200 })),
  );
  return render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter>
        <ToastProvider>
          <CompareResults result={r} findings={{ url: '/api/admin/analysis/results/j1/findings', version: 'v1' }} />
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('a comparison of sources larger than the scan limit', () => {
  it('says which source was not checked for a key, and how many keys were left out', async () => {
    show(result(['Only the first 5 entries of Third were read (the scan limit): a key not found among them is not reported as missing from it', '3 keys were not checked against every source, and are not listed'], 3));
    expect(await screen.findByText('zed')).toBeTruthy();
    // Missing from the second source, which was read completely; not known for the third.
    expect(screen.getAllByText('not present')).toHaveLength(1);
    expect(screen.getAllByText('not checked')).toHaveLength(1);
    expect(screen.getByText('Not checked')).toBeTruthy();
    expect(screen.getByText('beyond the scan limit')).toBeTruthy();
    const alerts = screen.getAllByRole('status').map((a) => a.textContent);
    expect(alerts.some((a) => a?.includes('Only the first 5 entries of Third'))).toBe(true);
    expect(alerts.some((a) => a?.includes('3 keys were not checked'))).toBe(true);
    // The API's warnings say it; the general line of earlier results is not added to them.
    expect(alerts.some((a) => a?.includes('Some sources were larger than the scan limit'))).toBe(false);
  });

  it('keeps the general line for a result that carries no warnings, and shows no counter without unchecked keys', async () => {
    show(result());
    expect(await screen.findByText('zed')).toBeTruthy();
    expect(screen.getAllByRole('status').some((a) => a.textContent?.includes('Some sources were larger than the scan limit'))).toBe(true);
    expect(screen.queryByText('Not checked')).toBeNull();
  });
});
