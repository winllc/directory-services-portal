import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import type { FormDefinition } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { MembersCard } from '../MembersCard';
import { ToastProvider } from '../ui';

/*
 * P2-FEP-16: actions that could be started a second time while the first was on its way. The two
 * export buttons of a list each waited only for themselves; the member export and "Send test
 * event" did not wait at all; and "Withdraw request" and "Join" came back for a moment after
 * their answer, until the list they are in had been read again.
 */

const B = 'dc=example,dc=com';
const ENGINEERING = `cn=engineering,ou=groups,${B}`;
const admin = { username: 'admin', dn: `uid=admin,${B}`, displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const features = ['directory-editor', 'self-service-profile', 'form-builder', 'audit-log'].map((id) => ({ id, enabled: true }));
const form = {
  id: 'form-person',
  name: 'Person',
  objectClasses: ['inetOrgPerson'],
  rdnAttribute: 'uid',
  createdAt: '',
  updatedAt: '',
  fields: [{ id: 'f-cn', attribute: 'cn', label: 'Full name', widget: 'text', multiValued: false, required: false, readOnly: false, selfEditable: false }],
};
const staff = {
  id: 'def-staff',
  slug: 'staff',
  name: 'Staff',
  formId: 'form-person',
  baseDn: B,
  scope: 'sub',
  mode: 'readwrite',
  everyoneCanRead: false,
  listAttributes: ['cn'],
  searchAttributes: ['cn'],
  titleAttribute: 'cn',
  createContainers: [],
  selfMatch: { type: 'dn' },
  createdAt: '',
  updatedAt: '',
  access: 'write',
};
const hook = { id: 'w1', name: 'Ticketing', url: 'https://hooks.example.com/dsp', events: ['entry.changed'], definitionIds: [], enabled: true, createdBy: 'admin', createdAt: '2026-10-01T00:00:00Z', updatedAt: '2026-10-01T00:00:00Z' };
const group = (patch: object = {}) => ({
  definitionId: 'def-groups',
  definitionName: 'Groups',
  dn: ENGINEERING,
  name: 'engineering',
  member: false,
  owner: false,
  canManage: false,
  requestable: true,
  open: false,
  ...patch,
});
const detail = (patch: object = {}) => ({
  group: group(patch),
  owners: [],
  moreOwners: false,
  memberCount: 1,
  memberAttribute: 'member',
  requireReason: false,
  allowLeave: true,
  pendingRequests: 0,
  canManageOwners: false,
  canDelete: false,
});

type Answer = Response | Promise<Response>;
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
const file = () => new Response('a,b\r\n', { status: 200, headers: { 'X-DSP-Export-Count': '1', 'X-Audit-Count': '1' } });

/** An answer the test gives when it chooses to. */
function held() {
  let release!: (r: Response) => void;
  const answer = new Promise<Response>((r) => (release = r));
  return { answer, release: (r: Response) => act(async () => release(r)) };
}

/**
 * A fake API. `routes` answers "METHOD path" (the test's own; a function is asked each time), and
 * `asked` lists every request that way.
 */
function server(routes: Record<string, unknown | (() => Answer)>) {
  const asked: string[] = [];
  const fixed: Record<string, unknown> = {
    'GET /api/auth/me': { user: admin, consentRequired: false },
    'GET /api/info': { mode: 'memory', connected: true, version: '1' },
    'GET /api/license': { mode: 'FULL', state: 'VALID', message: '', evaluation: false, features },
    'GET /api/definitions': [staff],
    'GET /api/definitions/staff': { definition: staff, form },
    'GET /api/directories/def-staff/entries': { entries: [{ dn: `uid=alice,${B}`, attributes: { cn: ['Alice Archer'] } }], total: 1, page: 1, pageSize: 25, truncated: false },
    'GET /api/admin/audit': { events: [], total: 0, page: 1, pageSize: 50, scanned: 0, truncated: false, headSeq: 0, oldestSeq: null, oldestTime: null },
    'GET /api/admin/audit/actions': { categories: [], outcomes: [], severities: [], actions: [] },
    'GET /api/admin/webhooks': [hook],
    'GET /api/admin/webhooks/settings': { enabled: true, eventTypes: ['entry.changed'], allowedHosts: [], maxAttempts: 8 },
    'GET /api/admin/api-tokens/settings': { scopes: [], maxTokenDays: 365, defaultRateLimitPerMinute: 120 },
    'GET /api/groups/directories': [{ id: 'def-groups', name: 'Groups', slug: 'groups', requireReason: false, allowLeave: true }],
    'GET /api/groups/requests/summary': { toReview: 0, myPending: 0 },
    'GET /api/groups/def-groups/group/history': { items: [], total: 0, page: 1, pageSize: 20 },
    'GET /api/groups/def-groups/members': { items: [{ value: 'uid=carol', name: 'Carol Chen', dn: 'uid=carol', until: null }], total: 1, page: 1, pageSize: 25, partial: false },
  };
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string, init?: RequestInit) => {
      const key = `${init?.method ?? 'GET'} ${new URL(input, 'http://localhost').pathname}`;
      asked.push(key);
      const route = key in routes ? routes[key] : key in fixed ? fixed[key] : [];
      return typeof route === 'function' ? (route as () => Answer)() : json(route);
    }),
  );
  return { asked, count: (key: string) => asked.filter((k) => k === key).length };
}

const renderAt = (path: string) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <ToastProvider>
          <AuthProvider>
            <App />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

const button = (name: string | RegExp) => screen.getByRole('button', { name });

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

/** The browser's part of saving a file, which jsdom does not have. */
function savesFiles() {
  vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: vi.fn(() => 'blob:x'), revokeObjectURL: vi.fn() }));
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined);
}

describe('an export that is running', () => {
  it("a directory's: neither format can be started meanwhile", async () => {
    savesFiles();
    const exported = held();
    const api = server({ 'POST /api/directories/def-staff/export': () => exported.answer });
    renderAt('/d/staff');
    await screen.findByText('Alice Archer');
    fireEvent.click(button('Export CSV'));
    await waitFor(() => expect(api.count('POST /api/directories/def-staff/export')).toBe(1));
    expect(button('Export CSV')).toBeDisabled();
    expect(button('Export LDIF')).toBeDisabled();
    fireEvent.click(button('Export LDIF'));
    expect(api.count('POST /api/directories/def-staff/export')).toBe(1);

    await exported.release(file());
    await waitFor(() => expect(button('Export LDIF')).toBeEnabled());
    expect(button('Export CSV')).toBeEnabled();
  });

  it("the audit log's: neither format can be started meanwhile", async () => {
    savesFiles();
    const exported = held();
    const api = server({ 'GET /api/admin/audit/export': () => exported.answer });
    renderAt('/admin/audit');
    fireEvent.click(await screen.findByRole('button', { name: 'Export CSV' }));
    await waitFor(() => expect(api.count('GET /api/admin/audit/export')).toBe(1));
    expect(button('Export CSV')).toBeDisabled();
    expect(button('Export NDJSON')).toBeDisabled();
    fireEvent.click(button('Export NDJSON'));
    expect(api.count('GET /api/admin/audit/export')).toBe(1);

    await exported.release(file());
    await waitFor(() => expect(button('Export NDJSON')).toBeEnabled());
  });

  it("a group's members: the button waits", async () => {
    savesFiles();
    const exported = held();
    const api = server({
      'GET /api/groups/def-groups/group': detail({ member: true, owner: true, canManage: true }),
      'POST /api/groups/def-groups/members/export': () => exported.answer,
    });
    renderAt(`/groups/def-groups/group?dn=${encodeURIComponent(ENGINEERING)}`);
    fireEvent.click(await screen.findByRole('button', { name: 'Export CSV' }));
    await waitFor(() => expect(api.count('POST /api/groups/def-groups/members/export')).toBe(1));
    expect(button('Export CSV')).toBeDisabled();
    fireEvent.click(button('Export CSV'));
    expect(api.count('POST /api/groups/def-groups/members/export')).toBe(1);

    await exported.release(file());
    await waitFor(() => expect(button('Export CSV')).toBeEnabled());
  });

  it("an entry's members: neither format can be started meanwhile", async () => {
    savesFiles();
    const exported = held();
    const api = server({ 'POST /api/directories/def-staff/members/export': () => exported.answer });
    const groupForm = { id: 'f', name: 'g', fields: [{ attribute: 'member', label: 'Members', multiValued: true, type: 'text' }] } as unknown as FormDefinition;
    render(
      <QueryClientProvider client={new QueryClient()}>
        <MemoryRouter>
          <ToastProvider>
            <MembersCard definitionId="def-staff" dn={ENGINEERING} form={groupForm} attributes={{ member: [] }} canWrite={false} />
          </ToastProvider>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    fireEvent.click(button('Export CSV'));
    await waitFor(() => expect(api.count('POST /api/directories/def-staff/members/export')).toBe(1));
    expect(button('Export CSV')).toBeDisabled();
    expect(button('Export LDIF')).toBeDisabled();
    fireEvent.click(button('Export LDIF'));
    expect(api.count('POST /api/directories/def-staff/members/export')).toBe(1);

    await exported.release(file());
    await waitFor(() => expect(button('Export LDIF')).toBeEnabled());
  });
});

describe('a test event that is being queued', () => {
  it('is not queued a second time', async () => {
    const queued = held();
    const api = server({ 'POST /api/admin/webhooks/w1/test': () => queued.answer });
    renderAt('/admin/integrations');
    fireEvent.click(await screen.findByRole('tab', { name: 'Webhooks' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Send test event' }));
    await waitFor(() => expect(api.count('POST /api/admin/webhooks/w1/test')).toBe(1));
    expect(button('Send test event')).toBeDisabled();
    fireEvent.click(button('Send test event'));
    expect(api.count('POST /api/admin/webhooks/w1/test')).toBe(1);

    await queued.release(json({ deliveryId: 'd1' }));
    expect(await screen.findByText('Test event queued.')).toBeInTheDocument();
    await waitFor(() => expect(button('Send test event')).toBeEnabled());
  });
});

describe('a button that its own action takes away', () => {
  /** The list of groups: as the test gives it first, then (read again after the change) held. */
  function groupsThenHeld(first: object, key: string) {
    const again = held();
    let reads = 0;
    return { again, route: { [key]: () => (reads++ === 0 ? json(first) : again.answer) } };
  }

  it('"Withdraw request" in the list of groups waits until the list was read again', async () => {
    const list = groupsThenHeld({ groups: [group({ pendingRequestId: 'req-1' })], truncated: false }, 'GET /api/groups');
    const api = server({ ...list.route, 'POST /api/groups/requests/req-1/cancel': { id: 'req-1', status: 'cancelled' } });
    renderAt('/groups');
    fireEvent.click(await screen.findByRole('button', { name: 'Withdraw request' }));
    // The request is withdrawn, the list is being read again: the button is not back with the request as it was.
    await waitFor(() => expect(api.count('GET /api/groups')).toBe(2));
    expect(button('Withdraw request')).toBeDisabled();
    fireEvent.click(button('Withdraw request'));
    expect(api.count('POST /api/groups/requests/req-1/cancel')).toBe(1);

    await list.again.release(json({ groups: [group()], truncated: false }));
    expect(await screen.findByRole('button', { name: 'Request access' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Withdraw request' })).not.toBeInTheDocument();
    expect(api.count('POST /api/groups/requests/req-1/cancel')).toBe(1);
  });

  it('"Withdraw request" on the page of a group waits until the group was read again', async () => {
    const page = groupsThenHeld(detail({ pendingRequestId: 'req-1' }), 'GET /api/groups/def-groups/group');
    const api = server({ ...page.route, 'POST /api/groups/requests/req-1/cancel': { id: 'req-1', status: 'cancelled' } });
    renderAt(`/groups/def-groups/group?dn=${encodeURIComponent(ENGINEERING)}`);
    fireEvent.click(await screen.findByRole('button', { name: 'Withdraw request' }));
    await waitFor(() => expect(api.count('GET /api/groups/def-groups/group')).toBe(2));
    expect(button('Withdraw request')).toBeDisabled();
    fireEvent.click(button('Withdraw request'));
    expect(api.count('POST /api/groups/requests/req-1/cancel')).toBe(1);

    await page.again.release(json(detail()));
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Withdraw request' })).not.toBeInTheDocument());
  });

  it('"Join" waits until the list was read again', async () => {
    const list = groupsThenHeld({ groups: [group({ open: true })], truncated: false }, 'GET /api/groups');
    const api = server({ ...list.route, 'POST /api/groups/def-groups/join': { dn: ENGINEERING, attribute: 'member', added: ['uid=admin'], removed: [], partial: false } });
    renderAt('/groups');
    const row = (await screen.findByText('engineering')).closest('tr')!;
    fireEvent.click(within(row).getByRole('button', { name: 'Join' }));
    await waitFor(() => expect(api.count('GET /api/groups')).toBe(2));
    expect(within(row).getByRole('button', { name: 'Join' })).toBeDisabled();
    fireEvent.click(within(row).getByRole('button', { name: 'Join' }));
    expect(api.count('POST /api/groups/def-groups/join')).toBe(1);

    await list.again.release(json({ groups: [group({ open: true, member: true })], truncated: false }));
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Join' })).not.toBeInTheDocument());
    expect(await screen.findByText('You joined engineering.')).toBeInTheDocument();
  });
});
