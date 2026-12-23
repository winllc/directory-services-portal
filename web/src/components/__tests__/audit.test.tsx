import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, useLocation } from 'react-router-dom';
import type { AuditEvent, AuditPage, AuditStatus, LicenseStatus } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { auditBusyDelay } from '../../api/hooks';
import { ToastProvider } from '../ui';

const admin = { username: 'admin', dn: 'uid=admin,dc=x', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const alice = { username: 'alice', dn: 'uid=alice,dc=x', displayName: 'Alice Anderson', groups: [], isAdmin: false, authMethod: 'password' };

const license = (mode: LicenseStatus['mode'] = 'FULL'): LicenseStatus => ({
  product: 'directory-portal',
  mode,
  state: mode === 'FULL' ? 'VALID' : 'MISSING',
  message: mode === 'FULL' ? 'Licensed.' : 'No license is installed.',
  evaluation: false,
  features: [],
  details: { installationId: 'DP-7F3K-29QD', file: '/var/lib/ens/directory-portal/license.lic' },
});

function event(seq: number, extra: Partial<AuditEvent> = {}): AuditEvent {
  return {
    schema: 'ens-audit/1',
    id: `00000000-0000-4000-8000-${String(seq).padStart(12, '0')}`,
    seq,
    time: '2026-10-16T02:10:11.123Z',
    product: 'directory-portal',
    version: '1.0.0',
    host: 'portal-1',
    installationId: 'DP-7F3K-29QD',
    category: 'authentication',
    action: 'auth.login',
    outcome: 'success',
    severity: 'info',
    actor: { type: 'user', id: 'bob', name: 'Bob Baker', roles: ['USER'] },
    source: { ip: '10.1.2.3', userAgent: 'Mozilla/5.0' },
    target: { type: 'user', id: 'uid=bob,dc=x', name: 'Bob Baker' },
    reason: null,
    details: { method: 'password' },
    requestId: null,
    session: 'abcdef0123456789',
    prevHash: '0'.repeat(64),
    hash: 'f'.repeat(64),
    ...extra,
  };
}

const page = (events: AuditEvent[], total = events.length, p = 1): AuditPage => ({
  events,
  total,
  page: p,
  pageSize: 50,
  scanned: total,
  truncated: false,
  headSeq: 200,
  oldestSeq: 1,
  oldestTime: '2026-01-01T00:00:00.000Z',
});

const status: AuditStatus = {
  outputs: [
    { output: 'stdout', enabled: true, background: false, destination: 'ens.audit logger', lastDeliveredSeq: 200, lastDeliveredAt: null, backlog: 0, lastError: null, lastErrorAt: null, failingSince: null },
    { output: 'file', enabled: false, background: false, destination: null, lastDeliveredSeq: null, lastDeliveredAt: null, backlog: null, lastError: null, lastErrorAt: null, failingSince: null },
    { output: 'splunk', enabled: true, background: true, destination: 'https://splunk:8088/services/collector/event', lastDeliveredSeq: 150, lastDeliveredAt: '2026-10-16T02:00:00.000Z', backlog: 50, lastError: 'HEC returned HTTP 503', lastErrorAt: '2026-10-16T02:09:00.000Z', failingSince: '2026-10-16T01:50:00.000Z' },
    { output: 'syslog', enabled: false, background: true, destination: null, lastDeliveredSeq: null, lastDeliveredAt: null, backlog: null, lastError: null, lastErrorAt: null, failingSince: null },
  ],
  retentionDays: 0,
  headSeq: 200,
  oldestSeq: 1,
  oldestTime: '2026-01-01T00:00:00.000Z',
  store: '/data/audit',
  writer: 'single synchronized writer',
};

type Handler = (url: URL, init?: RequestInit) => Response | undefined;

function mockApi(user: object, routes: Record<string, unknown | Handler>) {
  const all: Record<string, unknown | Handler> = {
    '/api/auth/me': { user },
    '/api/info': { mode: 'memory', baseDn: 'dc=x', connected: true, version: '1' },
    '/api/license': license(),
    '/api/definitions': [],
    '/api/jobs': [],
    '/api/me/entries': [],
    '/api/admin/audit/actions': {
      categories: ['authentication', 'authorization', 'account', 'configuration', 'data', 'license', 'system', 'audit'],
      outcomes: ['success', 'failure', 'denied'],
      severities: ['info', 'notice', 'warning', 'alert'],
      actions: [
        { action: 'auth.login', category: 'authentication' },
        { action: 'entry.update', category: 'data' },
      ],
    },
    '/api/admin/audit/status': status,
    ...routes,
  };
  const fetchMock = vi.fn(async (input: string, init?: RequestInit) => {
    const url = new URL(input, 'http://localhost');
    const route = all[url.pathname];
    if (typeof route === 'function') {
      const r = (route as Handler)(url, init);
      if (r) return r;
    } else if (url.pathname in all) {
      return new Response(JSON.stringify(route), { status: 200 });
    }
    return new Response('{"error":"not found"}', { status: 404 });
  });
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}

const auditCalls = (fetchMock: ReturnType<typeof mockApi>, path = '/api/admin/audit') =>
  fetchMock.mock.calls.map((c) => new URL(c[0] as string, 'http://localhost')).filter((u) => u.pathname === path);

function Where() {
  return <div data-testid="path">{useLocation().pathname}</div>;
}

const renderAt = (path: string) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <ToastProvider>
          <AuthProvider>
            <App />
            <Where />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

afterEach(() => vi.unstubAllGlobals());

describe('audit log page', () => {
  it('lists events with severity, action, outcome, actor, target and source address', async () => {
    mockApi(admin, {
      '/api/admin/audit': page([
        event(2, { action: 'access.denied', category: 'authorization', outcome: 'denied', severity: 'warning', reason: 'Administrator access required' }),
        event(1),
      ]),
    });
    renderAt('/admin/audit');
    const table = await screen.findByRole('table');
    expect(await within(table).findByText('Access denied')).toBeInTheDocument();
    const rows = within(table).getAllByRole('row');
    expect(rows).toHaveLength(3);
    expect(within(rows[2]).getByText('Signed in')).toBeInTheDocument();
    expect(within(rows[2]).getByText('auth.login')).toBeInTheDocument();
    expect(within(rows[2]).getByText('info')).toBeInTheDocument();
    expect(within(rows[2]).getByText('bob (Bob Baker)')).toBeInTheDocument();
    expect(within(rows[2]).getByText('10.1.2.3')).toBeInTheDocument();
    expect(within(rows[2]).getByText('Success')).toBeInTheDocument();
    expect(within(rows[1]).getByText('Denied')).toBeInTheDocument();
    expect(within(rows[1]).getByText('warning')).toBeInTheDocument();
    // Local time, with UTC on hover.
    expect(within(rows[2]).getByTitle('2026-10-16T02:10:11.123Z (UTC)')).toBeInTheDocument();
  });

  it('filters and pages on the server', async () => {
    const fetchMock = mockApi(admin, {
      '/api/admin/audit': (url: URL) => new Response(JSON.stringify(page([event(Number(url.searchParams.get('page') ?? 1))], 120))),
    });
    const user = userEvent.setup();
    renderAt('/admin/audit');
    expect(await screen.findByText('120 events · page 1 of 3')).toBeInTheDocument();

    await user.selectOptions(screen.getByLabelText('Category'), 'authentication');
    await user.selectOptions(screen.getByLabelText('Severity'), 'warning');
    await user.type(screen.getByLabelText('Source IP'), '10.1');
    await waitFor(() => {
      const last = auditCalls(fetchMock).at(-1)!;
      expect(last.searchParams.get('category')).toBe('authentication');
      expect(last.searchParams.get('severity')).toBe('warning');
      expect(last.searchParams.get('ip')).toBe('10.1');
    });

    await user.click(screen.getByRole('button', { name: /Next/ }));
    await waitFor(() => expect(auditCalls(fetchMock).at(-1)!.searchParams.get('page')).toBe('2'));
    expect(auditCalls(fetchMock).at(-1)!.searchParams.get('pageSize')).toBe('50');
  });

  it('asks for an estimated total and says when there are at least that many events', async () => {
    const fetchMock = mockApi(admin, {
      '/api/admin/audit': (url: URL) =>
        new Response(JSON.stringify({ ...page([event(Number(url.searchParams.get('page') ?? 1))], 551), totalExact: false })),
    });
    const user = userEvent.setup();
    renderAt('/admin/audit');
    expect(await screen.findByText('551+ events · page 1 of 12+')).toBeInTheDocument();
    expect(auditCalls(fetchMock).at(-1)!.searchParams.get('exactTotal')).toBe('false');
    await user.click(screen.getByRole('button', { name: /Next/ }));
    expect(await screen.findByText('551+ events · page 2 of 12+')).toBeInTheDocument();
  });

  it('continues a search the server cut short, below the last event it read', async () => {
    const fetchMock = mockApi(admin, {
      '/api/admin/audit': (url: URL) => {
        const before = url.searchParams.get('beforeSeq');
        // The first request stops at event 4,200; the continuation reaches the oldest event.
        return new Response(
          JSON.stringify(
            before
              ? { ...page([event(Number(before) - 5)], 1), scanned: 4_199, truncated: false, continueBefore: null }
              : { ...page([event(9_000)], 1), scanned: 5_000, truncated: true, totalExact: false, continueBefore: 4_200 },
          ),
        );
      },
    });
    const user = userEvent.setup();
    renderAt('/admin/audit?action=entry.delete&page=3');
    expect(await screen.findByText(/stopped after reading the newest 5,000 events; older events have not been searched yet/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Search further back' }));

    expect(await screen.findByText(/Showing matches among the events before event 4,200/)).toBeInTheDocument();
    const continued = auditCalls(fetchMock).at(-1)!.searchParams;
    expect(continued.get('beforeSeq')).toBe('4200');
    expect(continued.get('action')).toBe('entry.delete');
    expect(continued.get('page')).toBe('1');
    expect(screen.queryByText(/stopped after reading/)).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Back to the newest events' }));
    await waitFor(() => expect(screen.queryByText(/Showing matches among the events before/)).not.toBeInTheDocument());
    expect(auditCalls(fetchMock).at(-1)!.searchParams.get('beforeSeq')).toBeNull();

    // A changed filter starts again at the newest events.
    await user.click(await screen.findByRole('button', { name: 'Search further back' }));
    expect(await screen.findByText(/Showing matches among the events before event 4,200/)).toBeInTheDocument();
    await user.selectOptions(screen.getByLabelText('Outcome'), 'failure');
    await waitFor(() => expect(auditCalls(fetchMock).at(-1)!.searchParams.get('outcome')).toBe('failure'));
    expect(auditCalls(fetchMock).at(-1)!.searchParams.get('beforeSeq')).toBeNull();
  });

  it('offers to search further back only once the matches found so far have been shown', async () => {
    mockApi(admin, {
      '/api/admin/audit': (url: URL) =>
        new Response(
          JSON.stringify({
            ...page([event(9_000 - Number(url.searchParams.get('page') ?? 1))], 120),
            scanned: 5_000,
            truncated: true,
            totalExact: true,
            continueBefore: 4_200,
          }),
        ),
    });
    const user = userEvent.setup();
    renderAt('/admin/audit?action=entry.delete');
    // Three pages of matches among the events read so far: continuing from page 1 would skip two of them.
    expect(await screen.findByText(/The matches found so far go on to page 3/)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Search further back' })).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /Next/ }));
    await user.click(await screen.findByRole('button', { name: /Next/ }));
    expect(await screen.findByRole('button', { name: 'Search further back' })).toBeInTheDocument();
    expect(screen.queryByText(/The matches found so far go on/)).not.toBeInTheDocument();
  });

  it('says when the names of an entry could not all be read', async () => {
    mockApi(admin, { '/api/admin/audit': { ...page([event(7)], 1), renamesIncomplete: true } });
    renderAt('/admin/audit?target=uid%3Dbob%2Cdc%3Dx');
    expect(await screen.findByText(/earlier and later names could not all be read in time/)).toBeInTheDocument();
  });

  it('opens every field of an event, with its JSON, seq and hash', async () => {
    mockApi(admin, {
      '/api/admin/audit': page([event(7, { action: 'entry.update', category: 'data', details: { 'mail.old': 'a@x', 'mail.new': 'b@x', definitionId: 'def-staff' } })]),
    });
    const user = userEvent.setup();
    renderAt('/admin/audit');
    await user.click(await screen.findByText('Updated entry'));
    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByRole('heading', { name: 'Updated entry · seq 7' })).toBeInTheDocument();
    expect(within(dialog).getByText('f'.repeat(64))).toBeInTheDocument();
    expect(within(dialog).getByText('a@x')).toBeInTheDocument();
    expect(within(dialog).getByText('b@x')).toBeInTheDocument();
    expect(within(dialog).getByLabelText('Event JSON').textContent).toContain('"schema": "ens-audit/1"');
  });

  it('exports the current filter as CSV', async () => {
    const fetchMock = mockApi(admin, {
      '/api/admin/audit': page([event(1)]),
      '/api/admin/audit/export': () => new Response('seq,time\r\n1,x\r\n', { status: 200, headers: { 'X-Audit-Count': '1' } }),
    });
    const createObjectURL = vi.fn(() => 'blob:x');
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL, revokeObjectURL: vi.fn() }));
    const user = userEvent.setup();
    renderAt('/admin/audit?category=authentication&outcome=failure');
    await screen.findByText('Signed in');
    await user.click(screen.getByRole('button', { name: 'Export CSV' }));
    await waitFor(() => expect(auditCalls(fetchMock, '/api/admin/audit/export')).toHaveLength(1));
    const call = auditCalls(fetchMock, '/api/admin/audit/export')[0];
    expect(call.searchParams.get('format')).toBe('csv');
    expect(call.searchParams.get('category')).toBe('authentication');
    expect(call.searchParams.get('outcome')).toBe('failure');
    expect(await screen.findByText('Exported 1 event as CSV.')).toBeInTheDocument();
  });

  // P2-AUD-03 / P2-FEP-03: only X-Audit-Count was read, so a file that stopped at the search's
  // limits, or at 100,000 events, was announced like a complete one.
  it.each([
    ['X-Audit-Truncated', 'The search stopped before it reached the oldest events'],
    ['X-Audit-Limited', 'More than 2 events match'],
  ])('says so when the exported file is not complete (%s)', async (header, explanation) => {
    mockApi(admin, {
      '/api/admin/audit': page([event(1)]),
      '/api/admin/audit/export': () => new Response('seq,time\r\n1,x\r\n2,y\r\n', { status: 200, headers: { 'X-Audit-Count': '2', [header]: 'true' } }),
    });
    const saved: string[] = [];
    const createObjectURL = vi.fn(() => 'blob:x');
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL, revokeObjectURL: vi.fn() }));
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      saved.push(this.download);
    });
    try {
      const user = userEvent.setup();
      renderAt('/admin/audit');
      await screen.findByText('Signed in');
      await user.click(screen.getByRole('button', { name: 'Export CSV' }));
      // It stays on the page, and the saved file's name carries it too.
      const note = await screen.findByText('The exported file is not complete');
      expect(note.closest('[role="alert"], .alert')?.textContent ?? document.body.textContent).toContain(explanation);
      expect(document.body.textContent).toContain('Narrow the search with a start and end time');
      expect(screen.queryByText('Exported 2 events as CSV.')).not.toBeInTheDocument();
      expect(saved).toHaveLength(1);
      expect(saved[0]).toMatch(/^audit-\d{4}-\d{2}-\d{2}-partial\.csv$/);
    } finally {
      click.mockRestore();
    }
  });

  it('names a complete export without "partial"', async () => {
    mockApi(admin, {
      '/api/admin/audit': page([event(1)]),
      '/api/admin/audit/export': () => new Response('seq,time\r\n1,x\r\n', { status: 200, headers: { 'X-Audit-Count': '1' } }),
    });
    const saved: string[] = [];
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: vi.fn(() => 'blob:x'), revokeObjectURL: vi.fn() }));
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      saved.push(this.download);
    });
    try {
      const user = userEvent.setup();
      renderAt('/admin/audit');
      await screen.findByText('Signed in');
      await user.click(screen.getByRole('button', { name: 'Export NDJSON' }));
      expect(await screen.findByText('Exported 1 event as NDJSON.')).toBeInTheDocument();
      expect(screen.queryByText('The exported file is not complete')).not.toBeInTheDocument();
      expect(saved[0]).toMatch(/^audit-\d{4}-\d{2}-\d{2}\.ndjson$/);
    } finally {
      click.mockRestore();
    }
  });

  it('verifies the chain and shows the result', async () => {
    mockApi(admin, {
      '/api/admin/audit': page([]),
      '/api/admin/audit/verify': (_url: URL, init?: RequestInit) =>
        init?.method === 'POST'
          ? new Response(
              JSON.stringify({ intact: false, brokenSeq: 42, problem: 'hash', anchorSeq: 1, anchorIsGenesis: true, lastSeq: 41, checked: 41, unreadableLines: 0, message: 'Broken at seq 42: the event\'s content does not match its hash.', verifiedAt: '' }),
            )
          : undefined,
    });
    const user = userEvent.setup();
    renderAt('/admin/audit');
    await user.click(await screen.findByRole('button', { name: 'Verify integrity' }));
    expect(await screen.findByText('Broken at seq 42')).toBeInTheDocument();
  });

  it('shows delivery status per output and the retention setting', async () => {
    mockApi(admin, { '/api/admin/audit': page([]) });
    const user = userEvent.setup();
    renderAt('/admin/audit');
    await user.click(await screen.findByRole('tab', { name: 'Delivery' }));
    const table = await screen.findByRole('table', { name: 'Delivery status' });
    const splunk = within(table).getByText('Splunk HEC').closest('tr')!;
    expect(within(splunk).getByText('Failing')).toBeInTheDocument();
    expect(within(splunk).getByText('50')).toBeInTheDocument();
    expect(within(splunk).getByText('HEC returned HTTP 503')).toBeInTheDocument();
    expect(screen.getByText(/Kept forever/)).toBeInTheDocument();
  });

  it('creates an API token, shows it once, and revokes tokens', async () => {
    const tokens = [
      { id: 't1', name: 'Splunk', prefix: 'ensat_abcdef', createdBy: 'admin', createdAt: '2026-10-01T00:00:00.000Z', expiresAt: '2026-12-30T00:00:00.000Z', lastUsedAt: null, revokedAt: null, revokedBy: null, status: 'active', active: true },
      { id: 't0', name: 'Old SIEM', prefix: 'ensat_oldold', createdBy: 'admin', createdAt: '2026-01-01T00:00:00.000Z', expiresAt: '2026-04-01T00:00:00.000Z', lastUsedAt: null, revokedAt: null, revokedBy: null, status: 'expired', active: false },
    ];
    const fetchMock = mockApi(admin, {
      '/api/admin/audit': page([]),
      '/api/admin/audit/tokens': (_url: URL, init?: RequestInit) =>
        init?.method === 'POST'
          ? new Response(JSON.stringify({ token: { ...tokens[0], id: 't2', name: 'SIEM' }, secret: 'ensat_SECRETVALUE' }), { status: 201 })
          : new Response(JSON.stringify(tokens)),
      '/api/admin/audit/tokens/t1': () => new Response(JSON.stringify({ ...tokens[0], active: false })),
    });
    const user = userEvent.setup();
    renderAt('/admin/audit');
    await user.click(await screen.findByRole('tab', { name: 'API tokens' }));
    expect(await screen.findByText('ensat_abcdef…')).toBeInTheDocument();
    // An expired token says so, and has nothing to revoke.
    const old = screen.getByText('ensat_oldold…').closest('tr')!;
    expect(within(old).getByText('Expired')).toBeInTheDocument();
    expect(within(old).queryByRole('button', { name: 'Revoke' })).not.toBeInTheDocument();
    await user.type(screen.getByLabelText('New token'), 'SIEM');
    await user.clear(screen.getByLabelText(/Expires after/));
    await user.type(screen.getByLabelText(/Expires after/), '30');
    await user.click(screen.getByRole('button', { name: 'Create token' }));
    expect(await screen.findByTestId('audit-token-secret')).toHaveTextContent('ensat_SECRETVALUE');
    const post = fetchMock.mock.calls.find((c) => (c[0] as string).endsWith('/api/admin/audit/tokens') && c[1]?.method === 'POST')!;
    expect(JSON.parse(post[1]!.body as string)).toEqual({ name: 'SIEM', expiresInDays: 30 });
    await user.click(screen.getByRole('button', { name: 'Done' }));
    expect(screen.queryByText('ensat_SECRETVALUE')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Revoke' }));
    await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Revoke' }));
    await waitFor(() =>
      expect(fetchMock.mock.calls.some((c) => (c[0] as string).endsWith('/api/admin/audit/tokens/t1') && c[1]?.method === 'DELETE')).toBe(true),
    );
  });

  /*
   * P2-FEP-14: the new token is shown once. Its dialog closed on Escape and on a click beside it,
   * and the value was handed to the tab that asked: a tab left before the answer came never got it.
   */
  it('keeps a new API token up until Done, also when its tab was left before the answer came', async () => {
    let answer!: (r: Response) => void;
    mockApi(admin, {
      '/api/admin/audit': page([]),
      '/api/admin/audit/tokens': ((_url: URL, init?: RequestInit) =>
        init?.method === 'POST' ? new Promise<Response>((r) => (answer = r)) : new Response('[]')) as unknown as Handler,
    });
    const user = userEvent.setup();
    renderAt('/admin/audit');
    await user.click(await screen.findByRole('tab', { name: 'API tokens' }));
    await user.type(await screen.findByLabelText('New token'), 'SIEM');
    await user.click(screen.getByRole('button', { name: 'Create token' }));
    // The answer is slow, and the administrator looks at another tab meanwhile.
    await user.click(screen.getByRole('tab', { name: 'Events' }));
    await act(async () => answer(new Response(JSON.stringify({ token: { id: 't2', name: 'SIEM', prefix: 'ensat_abcdef' }, secret: 'ensat_SECRETVALUE' }), { status: 201 })));
    expect(await screen.findByTestId('audit-token-secret')).toHaveTextContent('ensat_SECRETVALUE');

    // Shown once: neither Escape nor a click beside the dialog closes it, and it has no Close button.
    const dialog = screen.getByRole('dialog', { name: 'Token created' });
    await user.keyboard('{Escape}');
    fireEvent.mouseDown(dialog.parentElement!);
    fireEvent.click(dialog.parentElement!);
    expect(screen.getByTestId('audit-token-secret')).toBeInTheDocument();
    expect(within(dialog).queryByRole('button', { name: 'Close' })).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    await waitFor(() => expect(screen.queryByTestId('audit-token-secret')).not.toBeInTheDocument());
  });

  // P2-FEP-04: the two places for searching the history are taken (an export, another administrator).
  it('says when the search places are taken and offers to try again', async () => {
    auditBusyDelay.ms = 10;
    let busy = false;
    const fetchMock = mockApi(admin, {
      '/api/admin/audit': (url: URL) =>
        busy
          ? new Response(JSON.stringify({ error: 'Other audit searches are running; try again in a moment', code: 'busy' }), { status: 429 })
          : new Response(JSON.stringify(page([event(url.searchParams.get('category') ? 9 : 1)]))),
    });
    const user = userEvent.setup();
    try {
      renderAt('/admin/audit');
      const table = await screen.findByRole('table');
      expect(await within(table).findByText('Signed in')).toBeInTheDocument();

      busy = true;
      await user.selectOptions(screen.getByLabelText('Category'), 'authentication');
      expect(await screen.findByText('Other audit searches are running')).toBeInTheDocument();
      // Asked three times in all before saying so.
      expect(auditCalls(fetchMock).filter((u) => u.searchParams.get('category') === 'authentication')).toHaveLength(3);

      busy = false;
      await user.click(screen.getByRole('button', { name: 'Try again' }));
      await waitFor(() => expect(screen.queryByText('Other audit searches are running')).not.toBeInTheDocument());
      expect(auditCalls(fetchMock).filter((u) => u.searchParams.get('category') === 'authentication')).toHaveLength(4);
      expect(await within(table).findByText('Signed in')).toBeInTheDocument();
    } finally {
      auditBusyDelay.ms = 1_500;
    }
  });

  // The notice and its button stay while the search it started runs (they went, and came back seconds later without the focus).
  it('keeps the notice and the pressed button while trying again', async () => {
    auditBusyDelay.ms = 10;
    let answer: 'busy' | 'held' | 'ok' = 'ok';
    let release: (r: Response) => void = () => undefined;
    const busyAnswer = () => new Response(JSON.stringify({ error: 'Other audit searches are running; try again in a moment', code: 'busy' }), { status: 429 });
    const fetchMock = mockApi(admin, {
      '/api/admin/audit': ((url: URL) =>
        answer === 'busy'
          ? busyAnswer()
          : answer === 'held'
            ? new Promise<Response>((r) => (release = r))
            : new Response(JSON.stringify(page([event(url.searchParams.get('category') ? 9 : 1)])))) as unknown as Handler,
    });
    const searches = () => auditCalls(fetchMock).filter((u) => u.searchParams.get('category') === 'authentication').length;
    const user = userEvent.setup();
    try {
      renderAt('/admin/audit');
      expect(await within(await screen.findByRole('table')).findByText('Signed in')).toBeInTheDocument();
      answer = 'busy';
      await user.selectOptions(screen.getByLabelText('Category'), 'authentication');
      expect(await screen.findByText('Other audit searches are running')).toBeInTheDocument();
      const before = searches();

      // The retry is on its way: the notice is still there, the button says it is busy and keeps the focus.
      answer = 'held';
      const button = screen.getByRole('button', { name: 'Try again' });
      await user.click(button);
      await waitFor(() => expect(searches()).toBe(before + 1));
      expect(screen.getByText('Other audit searches are running')).toBeInTheDocument();
      expect(screen.getByRole('button', { name: 'Try again' })).toBe(button);
      expect(button).toHaveAttribute('aria-busy', 'true');
      expect(button).toHaveFocus();
      // Pressed again meanwhile: no second search.
      await user.click(button);
      expect(searches()).toBe(before + 1);

      // Still taken (asked three times in all again): the same notice and button, ready, focus kept.
      answer = 'busy';
      release(busyAnswer());
      await waitFor(() => expect(button).toHaveAttribute('aria-busy', 'false'));
      expect(searches()).toBe(before + 3);
      expect(screen.getByRole('button', { name: 'Try again' })).toBe(button);
      expect(button).toHaveFocus();

      // A place is free: the search runs, the notice goes, and the focus goes to the page's content.
      answer = 'ok';
      await user.click(button);
      await waitFor(() => expect(screen.queryByText('Other audit searches are running')).not.toBeInTheDocument());
      await waitFor(() => expect(document.getElementById('main')).toHaveFocus());
    } finally {
      auditBusyDelay.ms = 1_500;
    }
  });

  it('is for administrators only', async () => {
    mockApi(alice, { '/api/admin/audit': page([event(1)]) });
    renderAt('/admin/audit');
    expect(await screen.findByRole('heading', { name: 'Administrators only' })).toBeInTheDocument();
    expect(screen.queryByRole('heading', { name: 'Audit log' })).not.toBeInTheDocument();
  });

  it('stays open to administrators while the portal is unlicensed', async () => {
    mockApi(admin, { '/api/license': license('UNLICENSED'), '/api/admin/audit': page([event(1)]) });
    renderAt('/admin/audit');
    expect(await screen.findByRole('heading', { name: 'Audit log' })).toBeInTheDocument();
    expect(screen.getByTestId('path')).toHaveTextContent('/admin/audit');
    expect(await screen.findByText('Signed in')).toBeInTheDocument();
  });
});
