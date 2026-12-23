import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import type { PermissionGrant } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * Granting access (who may change what) through the Permissions page: the grant the page sends is
 * the subject the administrator picked, with the access level they chose, and a white-pages
 * directory can only ever be granted view access.
 */

const B = 'dc=example,dc=com';
const HR = `cn=hr,ou=groups,${B}`;
const admin = { username: 'admin', dn: `uid=admin,ou=people,${B}`, displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const features = ['directory-editor', 'self-service-profile', 'form-builder', 'metrics', 'data-analysis'].map((id) => ({ id, enabled: true }));

const def = (id: string, name: string, mode: 'readwrite' | 'readonly') => ({
  id,
  slug: id.replace('def-', ''),
  name,
  formId: 'form',
  baseDn: B,
  scope: 'sub',
  mode,
  everyoneCanRead: mode === 'readonly',
  listAttributes: [],
  searchAttributes: [],
  titleAttribute: 'cn',
  createContainers: [],
  selfMatch: { type: 'none' },
  createdAt: '',
  updatedAt: '',
});

interface Options {
  /** The name list fails with this status (the form builder's own list always answers "not licensed"). */
  namesFail?: number;
  /** The LDAP directories; none: a single one, which the page does not show. */
  directories?: { id: string; name: string }[] | Promise<{ id: string; name: string }[]>;
  /** Answers a search for users or groups; none: two groups. */
  subjects?: (params: URLSearchParams) => unknown[] | Promise<unknown[]>;
  /** The grants there are; none: Bob may edit Devices. */
  grants?: PermissionGrant[];
}

function server(opts: Options = {}) {
  const grants: PermissionGrant[] = opts.grants ?? [
    { id: 'g-bob', definitionId: 'def-devices', subjectType: 'user', subject: 'bob', subjectLabel: 'Bob Baker (bob)', access: 'write', createdAt: '' },
  ];
  const sent: { method: string; url: string; body: unknown }[] = [];
  const searches: string[] = [];
  const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init?: RequestInit) => {
      const method = init?.method ?? 'GET';
      const path = url.split('?')[0];
      const body = init?.body ? JSON.parse(String(init.body)) : undefined;
      if (method !== 'GET') sent.push({ method, url, body });
      if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
      if (path === '/api/info') return json({ mode: 'memory', connected: true, version: '1' });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
      // The form builder's list is not this page's to read: it answers as it does without that feature.
      if (path === '/api/admin/definitions') {
        return json({ error: "Form builder is not included in this portal's license.", code: 'feature_not_licensed', feature: 'form-builder' }, 403);
      }
      if (path === '/api/admin/definition-names') {
        if (opts.namesFail) return json({ error: 'The configuration could not be read' }, opts.namesFail);
        return json(
          [def('def-devices', 'Devices', 'readwrite'), def('def-whitepages', 'White pages', 'readonly')].map((d) => ({
            id: d.id,
            slug: d.slug,
            name: d.name,
            baseDn: d.baseDn,
            mode: d.mode,
            everyoneCanRead: d.everyoneCanRead,
          })),
        );
      }
      if (path === '/api/admin/directories') {
        const list = (await opts.directories) ?? [{ id: 'corp', name: 'Corporate' }];
        return json({
          directories: list.map((d, i) => ({ ...d, primary: i === 0, servers: [], serverSelection: 'failover', enabled: true, baseDn: B, x509: false, sso: false })),
          multiDirectoryLicensed: true,
        });
      }
      if (path === '/api/admin/grants' && method === 'GET') return json(grants);
      if (path === '/api/admin/grants' && method === 'POST') {
        const g = body as PermissionGrant;
        const existing = grants.findIndex((x) => x.definitionId === g.definitionId && x.subjectType === g.subjectType && x.subject === g.subject);
        const saved = { ...g, id: existing >= 0 ? grants[existing].id : `g-${grants.length + 1}`, createdAt: '' };
        if (existing >= 0) grants[existing] = saved;
        else grants.push(saved);
        return json(saved, 201);
      }
      if (path.startsWith('/api/admin/grants/') && method === 'DELETE') {
        grants.splice(grants.findIndex((g) => g.id === path.split('/').pop()), 1);
        return new Response(null, { status: 204 });
      }
      if (path === '/api/admin/subjects') {
        searches.push(url);
        if (opts.subjects) return json(await opts.subjects(new URL(url, 'http://x').searchParams));
        return json([
          { type: 'group', id: HR, label: 'hr', dn: HR },
          { type: 'group', id: `cn=helpdesk,ou=groups,${B}`, label: 'helpdesk', dn: `cn=helpdesk,ou=groups,${B}` },
        ]);
      }
      return json([]);
    }),
  );
  return { sent, grants, searches };
}

function renderAt(path: string) {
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
}

afterEach(() => vi.unstubAllGlobals());

describe('permissions page', () => {
  it('grants the picked group the chosen access, changes a grant and revokes one', async () => {
    const u = userEvent.setup();
    const api = server();
    renderAt('/admin/permissions?definition=def-devices');

    expect(await screen.findByText('Bob Baker (bob)')).toBeInTheDocument();
    await u.click(screen.getByRole('radio', { name: /Group/ }));
    await u.type(screen.getByLabelText('Search groups'), 'h');
    await u.click(await screen.findByRole('button', { name: /^Group hr/ }));
    await u.selectOptions(screen.getByLabelText('Access level'), 'write');
    await u.click(screen.getByRole('button', { name: 'Grant access' }));

    expect(await screen.findByText('Granted write access to hr')).toBeInTheDocument();
    expect(api.sent).toEqual([
      { method: 'POST', url: '/api/admin/grants', body: { definitionId: 'def-devices', subjectType: 'group', subject: HR, subjectLabel: 'hr', access: 'write' } },
    ]);

    // Lowering bob's access updates his grant (same subject), it doesn't add another.
    await u.selectOptions(screen.getByLabelText('Access for Bob Baker (bob)'), 'read');
    expect(await screen.findByText('Access updated')).toBeInTheDocument();
    expect(api.sent[1]).toEqual({
      method: 'POST',
      url: '/api/admin/grants',
      body: { definitionId: 'def-devices', subjectType: 'user', subject: 'bob', subjectLabel: 'Bob Baker (bob)', access: 'read' },
    });
    expect(api.grants.filter((g) => g.subject === 'bob')).toEqual([expect.objectContaining({ id: 'g-bob', access: 'read' })]);

    const hrRow = (await within(screen.getByRole('table')).findByText(HR)).closest('tr')!;
    await u.click(within(hrRow).getByRole('button', { name: 'Revoke' }));
    // Asked first, naming the subject and the directory; nothing is sent until confirmed.
    const confirm = await screen.findByRole('dialog', { name: 'Revoke access' });
    expect(confirm).toHaveTextContent('Revoke the access of hr (group) to');
    expect(api.sent).toHaveLength(2);
    await u.click(within(confirm).getByRole('button', { name: 'Revoke' }));
    expect(await screen.findByText('Access revoked')).toBeInTheDocument();
    expect(api.sent[2]).toEqual({ method: 'DELETE', url: '/api/admin/grants/g-2', body: undefined });
    expect(api.grants.map((g) => g.subject)).toEqual(['bob']);
  });

  it('only grants view access on a white-pages directory', async () => {
    const u = userEvent.setup();
    const api = server();
    renderAt('/admin/permissions?definition=def-whitepages');

    expect(await screen.findByText('This is a read-only definition: grants can only give view access.')).toBeInTheDocument();
    expect(screen.getByLabelText('Access level')).toBeDisabled();
    await u.click(screen.getByRole('radio', { name: /Group/ }));
    await u.type(screen.getByLabelText('Search groups'), 'h');
    await u.click(await screen.findByRole('button', { name: /^Group hr/ }));
    await u.click(screen.getByRole('button', { name: 'Grant access' }));

    expect(await screen.findByText('Granted read access to hr')).toBeInTheDocument();
    expect(api.sent.map((s) => (s.body as { access: string }).access)).toEqual(['read']);
  });

  /*
   * P2-FEP-02: grants are core administration, but the page took the directories' names from the
   * form builder's list, which a license without that feature refuses. It then said "No directory
   * definitions: create one first" although they exist and have grants.
   */
  it('names the directories without the form builder', async () => {
    server();
    renderAt('/admin/permissions');
    expect(await screen.findByText('Bob Baker (bob)')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /White pages/ })).toBeInTheDocument();
    expect(screen.getByText(B)).toBeInTheDocument(); // the base DN under the name, as before
    expect(screen.queryByText(/not included in this portal's license/)).toBeNull();
  });

  /*
   * P2-FEP-18: an address that names a definition that is gone (a link from before it was deleted)
   * showed the list of definitions and nothing beside it.
   */
  it('shows the first directory when the address names one that is gone', async () => {
    server();
    renderAt('/admin/permissions?definition=def-deleted');
    // The grants of the first definition, as without the parameter.
    expect(await screen.findByText('Bob Baker (bob)')).toBeInTheDocument();
    expect(screen.getByText(B)).toBeInTheDocument();
  });

  it('says that the directories could not be read, not that there are none', async () => {
    server({ namesFail: 500 });
    renderAt('/admin/permissions');
    expect(await screen.findByText('The configuration could not be read')).toBeInTheDocument();
    expect(screen.queryByText('No directory definitions')).toBeNull();
    expect(screen.queryByText('Create a directory definition first.')).toBeNull();
  });

  /*
   * P2-FEP-05: with several LDAP directories, the people found in one stayed on screen after
   * another was chosen, until its own answer arrived. Picking one of them stored a grant for
   * whoever has that login in the newly chosen directory.
   */
  it('offers only people found in the directory now chosen', async () => {
    const u = userEvent.setup();
    let release!: (rows: unknown[]) => void;
    const partners = new Promise<unknown[]>((r) => (release = r));
    const api = server({
      directories: [
        { id: 'corp', name: 'Corporate' },
        { id: 'partner', name: 'Partners' },
      ],
      subjects: (q) =>
        q.get('directory') === 'partner' ? partners : [{ type: 'user', id: 'bob', label: 'Bob Baker (bob)', dn: `uid=bob,ou=people,${B}` }],
    });
    renderAt('/admin/permissions?definition=def-devices');
    await u.type(await screen.findByLabelText('Search users'), 'b');
    expect(await screen.findByRole('button', { name: /^User Bob Baker/ })).toBeInTheDocument();

    await u.selectOptions(screen.getByLabelText('Directory of the user or group'), 'partner');
    // At once, before the other directory has answered: Corporate's Bob is not offered under Partners.
    expect(screen.queryByRole('button', { name: /^User Bob Baker/ })).toBeNull();
    release([{ type: 'user', id: 'bob', label: 'Robert Builder (bob)', dn: 'uid=bob,ou=people,dc=partner,dc=example' }]);
    await u.click(await screen.findByRole('button', { name: /^User Robert Builder/ }));
    await u.click(screen.getByRole('button', { name: 'Grant access' }));
    await screen.findByText('Granted read access to Robert Builder (bob)');
    expect(api.sent.at(-1)?.body).toMatchObject({ subject: 'bob', subjectLabel: 'Robert Builder (bob)', directory: 'partner' });
  });

  // Typing on within one directory keeps what was found on screen until the next answer is there (no flicker), as before.
  it('keeps the people found while the next search of the same directory runs', async () => {
    const u = userEvent.setup();
    let release!: (rows: unknown[]) => void;
    const longer = new Promise<unknown[]>((r) => (release = r));
    const api = server({
      subjects: (q) => (q.get('q') === 'bo' ? longer : [{ type: 'user', id: 'bob', label: 'Bob Baker (bob)', dn: `uid=bob,ou=people,${B}` }]),
    });
    renderAt('/admin/permissions?definition=def-devices');
    await u.type(await screen.findByLabelText('Search users'), 'b');
    expect(await screen.findByRole('button', { name: /^User Bob Baker/ })).toBeInTheDocument();

    await u.type(screen.getByLabelText('Search users'), 'o');
    await waitFor(() => expect(api.searches.some((url) => new URL(url, 'http://x').searchParams.get('q') === 'bo')).toBe(true));
    // That search has not answered: Bob is still offered, and nothing says nobody was found.
    expect(screen.getByRole('button', { name: /^User Bob Baker/ })).toBeInTheDocument();
    expect(screen.queryByText('No users found.')).toBeNull();
    release([{ type: 'user', id: 'boris', label: 'Boris Blake (boris)', dn: `uid=boris,ou=people,${B}` }]);
    expect(await screen.findByRole('button', { name: /^User Boris Blake/ })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /^User Bob Baker/ })).toBeNull();
  });

  it('does not search before it knows which directories there are', async () => {
    const u = userEvent.setup();
    let release!: (list: { id: string; name: string }[]) => void;
    const directories = new Promise<{ id: string; name: string }[]>((r) => (release = r));
    const api = server({ directories, subjects: () => [] });
    renderAt('/admin/permissions?definition=def-devices');
    await u.type(await screen.findByLabelText('Search users'), 'b');
    await new Promise((r) => setTimeout(r, 400)); // past the wait after typing
    // Not yet: without the list nobody can say which directory "none given" would search.
    expect(api.searches).toEqual([]);
    release([
      { id: 'corp', name: 'Corporate' },
      { id: 'partner', name: 'Partners' },
    ]);
    await waitFor(() => expect(api.searches.length).toBeGreaterThan(0));
    expect(api.searches.every((s) => s.includes('directory=corp'))).toBe(true);
  });
});

/*
 * P2-FEP-10: the overview matrix had one row per kind and name, so "jsmith" of Corporate and
 * "jsmith" of Partners (two people) shared a row whose cells showed whichever grant came first.
 * And every cell searched the whole list of grants.
 */
describe('the overview matrix', () => {
  const grant = (id: string, definitionId: string, subject: string, access: 'read' | 'write', directory?: string): PermissionGrant => ({
    id,
    definitionId,
    subjectType: 'user',
    subject,
    subjectLabel: `${subject} (${subject})`,
    access,
    createdAt: '',
    ...(directory ? { directory } : {}),
  });
  const two = [
    { id: 'corp', name: 'Corporate' },
    { id: 'partner', name: 'Partners' },
  ];
  const openMatrix = async () => {
    renderAt('/admin/permissions');
    await userEvent.click(await screen.findByRole('tab', { name: 'Overview matrix' }));
  };
  /** The rows of the matrix after "All signed-in users", as their cells' texts. */
  const rows = () => [...document.querySelectorAll('table.matrix tbody tr')].slice(1).map((tr) => [...tr.children].map((td) => td.textContent?.trim()));

  it('has a row per person: the same login in two directories is two rows', async () => {
    server({
      directories: two,
      // In Corporate (the definitions' directory, not named by the grant) jsmith may edit Devices;
      // the jsmith of Partners may view Devices and White pages.
      grants: [grant('g1', 'def-devices', 'jsmith', 'write'), grant('g2', 'def-devices', 'JSmith', 'read', 'partner'), grant('g3', 'def-whitepages', 'jsmith', 'read', 'partner')],
    });
    await openMatrix();
    await waitFor(() => expect(rows()).toHaveLength(2));
    expect(rows()).toEqual([
      ['jsmith (jsmith)Directory: Corporate', 'edit', '—'],
      ['JSmith (JSmith)Directory: Partners', 'view', 'view'],
    ]);
  });

  it('with one directory, has a row per login and does not name the directory', async () => {
    server({ grants: [grant('g1', 'def-devices', 'jsmith', 'write'), grant('g3', 'def-whitepages', 'JSMITH', 'read')] });
    await openMatrix();
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(rows()).toEqual([['jsmith (jsmith)', 'edit', 'view']]);
  });

  it('looks each cell up once, however many grants there are', async () => {
    // 1,500 people with a grant in each of the two definitions. Finding every cell's grant in the
    // list compared 3,000 cells with up to 3,000 grants. Counted here: how often a person's login
    // is put in lower case to be compared (a count, not a time, so it does not depend on the machine).
    const many = Array.from({ length: 1500 }, (_, i) => [grant(`a${i}`, 'def-devices', `user${i}`, 'write'), grant(`b${i}`, 'def-whitepages', `user${i}`, 'read')]).flat();
    server({ grants: many });
    const lowerCase = String.prototype.toLowerCase;
    let compared = 0;
    String.prototype.toLowerCase = function (this: string) {
      const lowered = lowerCase.call(this);
      if (lowered.startsWith('user')) compared++;
      return lowered;
    };
    try {
      await openMatrix();
      await waitFor(() => expect(rows()).toHaveLength(1500));
    } finally {
      String.prototype.toLowerCase = lowerCase;
    }
    // Once per grant and time the rows are worked out; it was over a million per render.
    expect(compared).toBeGreaterThan(0);
    expect(compared).toBeLessThan(50_000);
  }, 30_000);
});
