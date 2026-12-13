import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import type { FormDefinition } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * FE-10: search boxes that follow the URL (the directory list's search, the audit log's text
 * filters) take the URL's value when it changes by navigation (a sidebar link, Back, a link from
 * another page), and don't put an old filter back on the next keystroke.
 */

const B = 'dc=example,dc=com';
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

function server() {
  const calls: URL[] = [];
  const json = (body: unknown) => new Response(JSON.stringify(body), { status: 200 });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string) => {
      const url = new URL(input, 'http://localhost');
      calls.push(url);
      switch (url.pathname) {
        case '/api/auth/me':
          return json({ user: admin, consentRequired: false });
        case '/api/info':
          return json({ mode: 'memory', connected: true, version: '1' });
        case '/api/license':
          return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
        case '/api/definitions':
          return json([staff]);
        case '/api/definitions/staff':
          return json({ definition: staff, form });
        case '/api/directories/def-staff/entries':
          return json({ entries: [], total: 0, page: 1, pageSize: 25, truncated: false });
        case '/api/admin/audit':
          return json({ events: [], total: 0, page: 1, pageSize: 50, scanned: 0, truncated: false, headSeq: 0, oldestSeq: null, oldestTime: null });
        case '/api/admin/audit/actions':
          return json({ categories: [], outcomes: [], severities: [], actions: [] });
        default:
          return json([]);
      }
    }),
  );
  return (path: string) => calls.filter((u) => u.pathname === path);
}

/** Shows the URL, and goes back or to a path on demand (as Back and in-app links do). */
function Nav() {
  const location = useLocation();
  const navigate = useNavigate();
  return (
    <div>
      <div data-testid="url">{location.pathname + location.search}</div>
      <button onClick={() => navigate(-1)}>test-back</button>
      <button onClick={() => navigate('/admin/audit?target=uid%3Dbob')}>test-open-bob-history</button>
    </div>
  );
}

const renderAt = (...entries: string[]) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={entries} initialIndex={entries.length - 1}>
        <ToastProvider>
          <AuthProvider>
            <App />
            <Nav />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

afterEach(() => vi.unstubAllGlobals());

describe('search boxes that follow the URL', () => {
  it('a directory list follows a sidebar link and Back', async () => {
    const requests = server();
    const user = userEvent.setup();
    renderAt('/d/staff?q=smith', '/d/staff?q=jones');
    const box = await screen.findByRole('searchbox');
    expect(box).toHaveValue('jones');

    // Back: the URL's search is "smith" again, and so is the box.
    await user.click(screen.getByText('test-back'));
    await waitFor(() => expect(box).toHaveValue('smith'));

    // The sidebar's link to the same directory has no search: the box empties (it kept "smith").
    await user.click(within(screen.getByRole('complementary', { name: 'Main navigation' })).getByRole('link', { name: /Staff/ }));
    await waitFor(() => expect(screen.getByTestId('url')).toHaveTextContent(/^\/d\/staff$/));
    await waitFor(() => expect(box).toHaveValue(''));

    // Typing searches for what was typed alone (before: "smitha").
    await user.type(box, 'a');
    await waitFor(() => expect(requests('/api/directories/def-staff/entries').at(-1)!.searchParams.get('q')).toBe('a'));
    expect(screen.getByTestId('url')).toHaveTextContent('/d/staff?q=a');
  });

  it("the audit log's text filters follow a link and don't come back", async () => {
    const requests = server();
    const user = userEvent.setup();
    renderAt('/admin/audit?actor=alice');
    const actor = await screen.findByLabelText('Actor');
    expect(actor).toHaveValue('alice');

    // A link from an entry's page ("History") while the log is open: its target, and no actor.
    await user.click(screen.getByText('test-open-bob-history'));
    await waitFor(() => expect(screen.getByLabelText('Target')).toHaveValue('uid=bob'));
    expect(actor).toHaveValue('');

    // Typing in another filter keeps it so (before: the old actor was written back to the URL).
    await user.type(screen.getByLabelText('Source IP'), '10.1');
    await waitFor(() => expect(requests('/api/admin/audit').at(-1)!.searchParams.get('ip')).toBe('10.1'));
    const last = requests('/api/admin/audit').at(-1)!;
    expect(last.searchParams.get('actor')).toBeNull();
    expect(last.searchParams.get('target')).toBe('uid=bob');
    expect(screen.getByTestId('url').textContent).not.toContain('actor=');

    // The sidebar's "Audit log" link clears them all.
    await user.click(within(screen.getByRole('complementary', { name: 'Main navigation' })).getByRole('link', { name: /Audit log/ }));
    await waitFor(() => expect(screen.getByLabelText('Target')).toHaveValue(''));
    expect(screen.getByLabelText('Source IP')).toHaveValue('');
  });
});
