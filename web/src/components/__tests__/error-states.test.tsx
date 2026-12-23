import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, useLocation } from 'react-router-dom';
import type { FormDefinition } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { PersonSearch } from '../groups/GroupParts';
import { ToastProvider } from '../ui';

/*
 * FE-15: a failure is shown as a failure (a directory that doesn't answer isn't "Group not found"),
 * and a page past the end of a directory's list says so and offers a way back (it read "This
 * directory is empty"). FE-17: a copy that fails (no clipboard, or copying refused) says so instead
 * of doing nothing.
 */

const B = 'dc=example,dc=com';
const ALICE = `uid=alice,ou=people,${B}`;
const LAB = `cn=lab,ou=groups,${B}`;
const admin = { username: 'admin', dn: `uid=admin,${B}`, displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };

const form: FormDefinition = {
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
  scope: 'sub' as const,
  mode: 'readwrite' as const,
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

const features = ['directory-editor', 'self-service-profile', 'audit-log'].map((id) => ({ id, enabled: true }));
const licenseDetails = { installationId: 'inst-0042', file: 'license.lic', features: [] };

type Reply = { status: number; body: unknown };
const ok = (body: unknown): Reply => ({ status: 200, body });

/** A fake API: fixed answers, plus answers per path given by the test (one per call, the last repeats). */
function server(replies: Record<string, Reply[]> = {}) {
  const calls: URL[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string) => {
      const url = new URL(input, 'http://localhost');
      calls.push(url);
      const queued = replies[url.pathname];
      const fixed = (): Reply => {
        switch (url.pathname) {
          case '/api/auth/me':
            return ok({ user: admin, consentRequired: false });
          case '/api/info':
            return ok({ mode: 'memory', connected: true, version: '1' });
          case '/api/license':
            return ok({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features, details: licenseDetails });
          case '/api/definitions':
            return ok([staff]);
          case '/api/definitions/staff':
            return ok({ definition: staff, form });
          case '/api/directories/def-staff/entry':
            return ok({ dn: ALICE, attributes: { cn: ['Alice Archer'], uid: ['alice'] } });
          case '/api/groups/directories':
            return ok([{ id: 'def-groups', name: 'Groups', slug: 'groups', requireReason: true, allowLeave: true }]);
          case '/api/groups/requests/summary':
            return ok({ toReview: 0, myPending: 0 });
          default:
            return ok([]);
        }
      };
      const r = queued ? (queued.length > 1 ? queued.shift()! : queued[0]) : fixed();
      return new Response(JSON.stringify(r.body), { status: r.status });
    }),
  );
  return (path: string) => calls.filter((u) => u.pathname === path);
}

function Url() {
  const location = useLocation();
  return <div data-testid="url">{location.pathname + location.search}</div>;
}

const renderAt = (path: string) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[path]}>
        <ToastProvider>
          <AuthProvider>
            <App />
            <Url />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

/** Replaces the browser's clipboard (user-event installs its own on setup). */
function clipboard(value: unknown) {
  Object.defineProperty(navigator, 'clipboard', { value, configurable: true, writable: true });
}

afterEach(() => vi.unstubAllGlobals());

describe('a group that could not be read', () => {
  it('shows the error and a retry, and "Group not found" only for a missing group', async () => {
    const requests = server({
      '/api/groups/def-groups/group': [
        { status: 503, body: { error: 'The directory did not answer in time' } },
        { status: 404, body: { error: 'No such entry' } },
      ],
    });
    const user = userEvent.setup();
    renderAt(`/groups/def-groups/group?dn=${encodeURIComponent(LAB)}`);

    expect(await screen.findByText('The directory did not answer in time')).toBeInTheDocument();
    expect(screen.queryByText('Group not found')).not.toBeInTheDocument();

    // Trying again reads the group again; this time it is gone, and the page says that.
    await user.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('Group not found')).toBeInTheDocument();
    expect(requests('/api/groups/def-groups/group')).toHaveLength(2);
  });
});

describe('a person search that failed', () => {
  // P2-FEC-12: the list under the search box was empty, with neither an error nor "No one matches".
  it('shows the error, and "No one matches" only when the search answered', async () => {
    const requests = server({
      '/api/groups/def-groups/people': [{ status: 503, body: { error: 'The directory did not answer in time' } }, ok([])],
    });
    const user = userEvent.setup();
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <PersonSearch definitionId="def-groups" dn={LAB} label="Find someone to add" placeholder="Name, login or e-mail" actionLabel="Add" pending={false} onPick={() => undefined} />
      </QueryClientProvider>,
    );
    await user.type(screen.getByLabelText('Find someone to add'), 'geo');
    expect(await screen.findByRole('alert')).toHaveTextContent('The directory did not answer in time');
    expect(screen.queryByText(/No one matches/)).not.toBeInTheDocument();

    // Another search, which the directory answers: nobody by that name, and no error left.
    await user.type(screen.getByLabelText('Find someone to add'), 'rge');
    expect(await screen.findByText('No one matches “george”.')).toBeInTheDocument();
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
    expect(requests('/api/groups/def-groups/people')).toHaveLength(2);
  });
});

describe('a directory page past the end of the list', () => {
  it('says so and goes to the last page', async () => {
    const requests = server({
      '/api/directories/def-staff/entries': [
        ok({ entries: [], total: 30, page: 5, pageSize: 25, truncated: false }),
        ok({ entries: [{ dn: ALICE, attributes: { cn: ['Alice Archer'] } }], total: 30, page: 2, pageSize: 25, truncated: false }),
      ],
    });
    const user = userEvent.setup();
    renderAt('/d/staff?page=5');

    expect(await screen.findByText('Nothing on this page')).toBeInTheDocument();
    expect(screen.getByText('Page 5 is past the end of the list.')).toBeInTheDocument();
    expect(screen.queryByText('This directory is empty.')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Go to page 2' }));
    await waitFor(() => expect(screen.getByTestId('url')).toHaveTextContent('/d/staff?page=2'));
    await waitFor(() => expect(requests('/api/directories/def-staff/entries').at(-1)!.searchParams.get('page')).toBe('2'));
    expect(await screen.findByText('Alice Archer')).toBeInTheDocument();
  });

  it('with nothing left, goes to page 1', async () => {
    server({ '/api/directories/def-staff/entries': [ok({ entries: [], total: 0, page: 3, pageSize: 25, truncated: false })] });
    const user = userEvent.setup();
    renderAt('/d/staff?page=3');

    await user.click(await screen.findByRole('button', { name: 'Go to page 1' }));
    await waitFor(() => expect(screen.getByTestId('url')).toHaveTextContent(/^\/d\/staff$/));
    // Page 1 of an empty directory is the ordinary empty state.
    expect(await screen.findByText('No entries yet')).toBeInTheDocument();
  });
});

describe('copying', () => {
  afterEach(() => clipboard(undefined));

  it("an entry's DN: copied, refused, and without a clipboard", async () => {
    server();
    const user = userEvent.setup();
    const writeText = vi.fn(async () => undefined);
    clipboard({ writeText });
    renderAt(`/d/staff/entry?dn=${encodeURIComponent(ALICE)}`);
    const copy = await screen.findByRole('button', { name: 'Copy DN' });

    await user.click(copy);
    expect(writeText).toHaveBeenCalledWith(ALICE);
    expect(await screen.findByText('DN copied')).toBeInTheDocument();

    clipboard({ writeText: vi.fn(async () => Promise.reject(new DOMException('Denied', 'NotAllowedError'))) });
    await user.click(copy);
    expect(await screen.findByText('Copy failed: select the DN and copy it by hand.')).toBeInTheDocument();

    // A page served over plain http has no clipboard at all.
    clipboard(undefined);
    await user.click(copy);
    await waitFor(() => expect(screen.getAllByText('Copy failed: select the DN and copy it by hand.')).toHaveLength(2));
  });

  it('the installation id, refused', async () => {
    server();
    const user = userEvent.setup();
    clipboard({ writeText: vi.fn(async () => Promise.reject(new DOMException('Denied', 'NotAllowedError'))) });
    renderAt('/admin/license');

    const group = await screen.findByRole('group', { name: 'Installation id' });
    await user.click(within(group).getByRole('button', { name: /Copy/ }));
    expect(await screen.findByText('Copy failed: select the installation id and copy it by hand.')).toBeInTheDocument();
  });
});
