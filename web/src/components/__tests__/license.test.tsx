import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, useLocation } from 'react-router-dom';
import type { LicensedFeatureId, LicenseStatus } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

const admin = { username: 'admin', dn: 'uid=admin,dc=x', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const alice = { username: 'alice', dn: 'uid=alice,dc=x', displayName: 'Alice Anderson', groups: [], isAdmin: false, authMethod: 'password' };

const ALL: LicensedFeatureId[] = [
  'directory-editor',
  'form-builder',
  'self-service-profile',
  'white-pages',
  'smart-card-sign-in',
  'metrics',
  'data-analysis',
  'schema-transfer',
  'multi-directory',
];

function license(enabled: LicensedFeatureId[] = ALL, extra: Partial<LicenseStatus> = {}): LicenseStatus {
  return {
    product: 'directory-portal',
    mode: 'FULL',
    state: 'VALID',
    message: 'Licensed to Acme Corp until 2027-12-31.',
    evaluation: false,
    features: ALL.map((id) => ({ id, label: id, description: '', enabled: enabled.includes(id) })),
    details: {
      installationId: 'DP-7F3K-29QD',
      file: '/var/lib/ens/directory-portal/license.lic',
      licenseId: 'lic_1',
      revision: 1,
      licensee: 'Acme Corp',
      edition: 'subscription',
      notBefore: '2026-01-01T00:00:00Z',
      expiresAt: '2027-12-31T00:00:00Z',
      graceDays: 30,
      size: { quantity: 2500, unit: 'directory users' },
    },
    ...extra,
  };
}

const unlicensed = (): LicenseStatus => ({
  ...license([]),
  mode: 'UNLICENSED',
  state: 'MISSING',
  message: 'No license is installed. Upload one on the license screen.',
  details: { installationId: 'DP-7F3K-29QD', file: '/var/lib/ens/directory-portal/license.lic' },
});

type Handler = (method: string, body: unknown) => { status: number; body: unknown } | undefined;

function mockApi(user: object, routes: Record<string, unknown | Handler>) {
  const all: Record<string, unknown | Handler> = {
    '/api/auth/me': { user },
    '/api/info': { mode: 'memory', baseDn: 'dc=x', connected: true, version: '1' },
    '/api/definitions': [],
    '/api/jobs': [],
    '/api/me/entries': [],
    ...routes,
  };
  const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
    const path = url.split('?')[0];
    const route = all[path];
    if (typeof route === 'function') {
      const r = (route as Handler)(init?.method ?? 'GET', init?.body);
      if (r) return new Response(JSON.stringify(r.body), { status: r.status });
    } else if (path in all) {
      return new Response(JSON.stringify(route), { status: 200 });
    }
    return new Response('{"error":"not found"}', { status: 404 });
  });
  vi.stubGlobal('fetch', fetchMock);
  return fetchMock;
}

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

describe('licensed features', () => {
  it('hides navigation for features the license does not enable', async () => {
    mockApi(admin, { '/api/license': license(['directory-editor', 'metrics']) });
    renderAt('/');
    const nav = await screen.findByRole('navigation');
    expect(await within(nav).findByRole('link', { name: 'Metrics' })).toBeInTheDocument();
    expect(within(nav).getByRole('link', { name: 'Audit log' })).toBeInTheDocument();
    expect(within(nav).getByRole('link', { name: 'License' })).toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: 'Data analysis' })).not.toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: 'Forms' })).not.toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: 'My profile' })).not.toBeInTheDocument();
    expect(screen.getByText('Licensed to Acme Corp until 2027-12-31')).toBeInTheDocument();
  });

  it('explains instead of showing an unlicensed page opened directly', async () => {
    mockApi(admin, { '/api/license': license(['directory-editor', 'data-analysis']) });
    renderAt('/metrics');
    expect(await screen.findByRole('heading', { name: 'Metrics and dashboards is not licensed' })).toBeInTheDocument();
  });
});

/*
 * P2-FEP-18, the profile page: whoever had not signed in with a certificate read "Signed in with
 * Password", also after single sign-on; and "Open" was offered for one's entry without the license
 * for the directory pages, where it led to "not licensed".
 */
describe('my profile', () => {
  const mine = [
    {
      definition: { id: 'def-staff', slug: 'staff', name: 'Staff', access: 'read', titleAttribute: 'cn', mode: 'readwrite' },
      form: { id: 'form-person', name: 'Person', objectClasses: ['inetOrgPerson'], rdnAttribute: 'uid', fields: [] },
      entries: [{ dn: 'uid=alice,dc=x', attributes: { cn: ['Alice Anderson'] } }],
      editableFields: [],
    },
  ];

  it.each([
    ['oidc', 'Single sign-on (OpenID Connect)'],
    ['saml', 'Single sign-on (SAML)'],
    ['password', 'Password'],
  ])('says how one signed in (%s)', async (authMethod, shown) => {
    mockApi({ ...alice, authMethod }, { '/api/license': license() });
    renderAt('/me');
    const label = await screen.findByText('Signed in with');
    expect(label.nextElementSibling).toHaveTextContent(new RegExp(`^${shown.replace(/[()]/g, '\\$&')}$`));
  });

  it("offers to open one's entry only with the license for the directory pages", async () => {
    mockApi(alice, { '/api/license': license(['self-service-profile']), '/api/me/entries': mine });
    const first = renderAt('/me');
    expect(await screen.findByText('uid=alice,dc=x', { selector: '.self-entry code' })).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Open' })).not.toBeInTheDocument();
    first.unmount();

    mockApi(alice, { '/api/license': license(['self-service-profile', 'directory-editor']), '/api/me/entries': mine });
    renderAt('/me');
    expect(await screen.findByRole('link', { name: 'Open' })).toHaveAttribute('href', '/d/staff/entry?dn=uid%3Dalice%2Cdc%3Dx');
  });
});

describe('without a license', () => {
  it('sends administrators to the license screen, with the installation id and an upload', async () => {
    mockApi(admin, { '/api/license': unlicensed() });
    renderAt('/d/staff');
    expect(await screen.findByRole('heading', { name: 'License' })).toBeInTheDocument();
    expect(screen.getByTestId('path')).toHaveTextContent('/admin/license');
    expect(screen.getByText('This portal is not licensed')).toBeInTheDocument();
    expect(screen.getByLabelText('Installation id')).toHaveTextContent('DP-7F3K-29QD');
    expect(screen.getByLabelText('License file')).toBeInTheDocument();
    // Nothing else is reachable but the audit log (not a licensed feature); signing out is.
    const nav = screen.getByRole('navigation', { name: 'Administration' });
    expect(within(nav).getAllByRole('link').map((l) => l.textContent?.trim())).toEqual(['License', 'Audit log']);
    expect(screen.getByRole('button', { name: 'Sign out' })).toBeInTheDocument();
  });

  it('tells everyone else to ask their administrator', async () => {
    mockApi(alice, { '/api/license': { ...unlicensed(), details: undefined } });
    renderAt('/');
    expect(await screen.findByRole('heading', { name: 'This application is not licensed' })).toBeInTheDocument();
    expect(screen.getByText(/ask your administrator/)).toBeInTheDocument();
    expect(screen.getByTestId('path')).toHaveTextContent('/unlicensed');
    expect(screen.getByRole('button', { name: 'Sign out' })).toBeInTheDocument();
  });

  it('follows a license that goes away while the app is open (403 license_required)', async () => {
    let status = license();
    mockApi(admin, {
      '/api/license': () => ({ status: 200, body: status }),
      '/api/definitions': () => {
        status = unlicensed();
        return { status: 403, body: { error: 'No license is installed.', code: 'license_required', state: 'MISSING' } };
      },
    });
    renderAt('/');
    await waitFor(() => expect(screen.getByTestId('path')).toHaveTextContent('/admin/license'));
    expect(await screen.findByText('This portal is not licensed')).toBeInTheDocument();
  });
});

describe('license screen', () => {
  it('lists every feature and installs an uploaded file', async () => {
    const fetchMock = mockApi(admin, {
      '/api/license': license(['directory-editor']),
      '/api/admin/license': (method: string, body: unknown) =>
        method === 'POST' && String(body).includes('BEGIN ENS LICENSE')
          ? { status: 200, body: { installed: true, message: 'Licensed to Acme Corp until 2028-01-01.', license: license() } }
          : { status: 400, body: { error: 'This is a license for certalert, not directory-portal.', code: 'license_refused' } },
    });
    renderAt('/admin/license');
    expect(await screen.findByText('2,500 directory users')).toBeInTheDocument();
    expect(screen.getAllByLabelText('Included')).toHaveLength(1);
    expect(screen.getAllByLabelText('Not included')).toHaveLength(8);

    const user = userEvent.setup();
    const input = screen.getByLabelText('License file');
    await user.upload(input, new File(['certalert'], 'other.lic', { type: 'text/plain' }));
    await user.click(screen.getByRole('button', { name: 'Install license' }));
    expect(await screen.findByText('This is a license for certalert, not directory-portal.')).toBeInTheDocument();

    await user.upload(input, new File(['-----BEGIN ENS LICENSE-----\nx\n-----END ENS LICENSE-----'], 'ok.lic', { type: 'text/plain' }));
    await user.click(screen.getByRole('button', { name: 'Install license' }));
    expect(await screen.findByText('Licensed to Acme Corp until 2028-01-01.')).toBeInTheDocument();
    const post = fetchMock.mock.calls.find(([url, init]) => url === '/api/admin/license' && init?.method === 'POST');
    expect((post?.[1]?.headers as Record<string, string>)['Content-Type']).toMatch(/^text\/plain/);
  });
});

/*
 * P2-FEP-13: a license status that could not be read was to be shown as "not licensed" (in fact the
 * application never appeared: each time the request failed its parts asked again, and a spinner
 * replaced them while that ran, round and round); the answer to installing the first license was
 * lost with the bare license screen it replaces; and a file that could not be read did nothing.
 */
describe('a license status that could not be read', () => {
  /** The status fails until `up` is set. `asked` counts the requests for it. */
  const flaky = () => {
    const state = { up: false, asked: 0 };
    mockApi(admin, {
      '/api/license': () => {
        state.asked++;
        return state.up ? { status: 200, body: license(['directory-editor']) } : { status: 503, body: { error: 'The portal is starting' } };
      },
    });
    return state;
  };

  it('is an error with a way to try again, not "not licensed", on a licensed page', async () => {
    const state = flaky();
    renderAt('/d/staff');
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('The license could not be checked');
    expect(alert).toHaveTextContent('The portal is starting');
    expect(screen.queryByText(/is not licensed/)).not.toBeInTheDocument();
    // Asked once: the parts of the application that appear now do not each ask again.
    await new Promise((r) => setTimeout(r, 200));
    expect(state.asked).toBe(1);
    expect(screen.getByRole('alert')).toHaveTextContent('The license could not be checked');

    state.up = true;
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
    await waitFor(() => expect(screen.queryByText('The license could not be checked')).not.toBeInTheDocument());
    expect(screen.queryByText(/is not licensed/)).not.toBeInTheDocument();
    expect(state.asked).toBe(2);
  });

  it('is an error on the home page, not "Directories are not licensed"', async () => {
    const state = flaky();
    renderAt('/');
    expect(await screen.findByRole('alert')).toHaveTextContent('The license could not be checked');
    expect(screen.queryByText('Directories are not licensed')).not.toBeInTheDocument();

    state.up = true;
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
    expect(await screen.findByText('No directories yet')).toBeInTheDocument();
  });

  it('is an error on a page that either of two features opens', async () => {
    flaky();
    renderAt('/groups');
    expect(await screen.findByRole('alert')).toHaveTextContent('The license could not be checked');
    expect(screen.queryByText(/is not licensed/)).not.toBeInTheDocument();
  });

  it('still says "not licensed" for a feature the license does not include', async () => {
    mockApi(admin, { '/api/license': license(['data-analysis']) });
    renderAt('/');
    expect(await screen.findByText('Directories are not licensed')).toBeInTheDocument();
  });
});

describe('installing a license', () => {
  const file = () => new File(['-----BEGIN ENS LICENSE-----\nx\n-----END ENS LICENSE-----'], 'ok.lic', { type: 'text/plain' });

  it('says that the first license was installed, after the license screen gave way to the application', async () => {
    mockApi(admin, {
      '/api/license': unlicensed(),
      '/api/admin/license': () => ({ status: 200, body: { installed: true, message: 'Licensed to Acme Corp until 2028-01-01.', license: license() } }),
    });
    renderAt('/admin/license');
    const user = userEvent.setup();
    await user.upload(await screen.findByLabelText('License file'), file());
    await user.click(screen.getByRole('button', { name: 'Install license' }));
    // The whole application is there now (its menu), and so is the answer.
    expect(await screen.findByRole('link', { name: 'Home' })).toBeInTheDocument();
    expect(await screen.findByText('License installed. Licensed to Acme Corp until 2028-01-01.')).toBeInTheDocument();
  });

  it('says so when the file cannot be read', async () => {
    mockApi(admin, { '/api/license': license() });
    // A file that was removed, or that the browser may not read.
    class Unreadable {
      onerror: (() => void) | null = null;
      onload: (() => void) | null = null;
      error = null;
      result = null;
      readAsText() {
        queueMicrotask(() => this.onerror?.());
      }
    }
    vi.stubGlobal('FileReader', Unreadable);
    renderAt('/admin/license');
    const user = userEvent.setup();
    await user.upload(await screen.findByLabelText('License file'), file());
    await user.click(screen.getByRole('button', { name: 'Install license' }));
    expect(await screen.findByText('The license file could not be read. Choose it again.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Install license' })).toBeEnabled();
  });
});

describe('recorded clock time ahead of the clock', () => {
  it('explains it and lets an administrator reset it, after confirming', async () => {
    const ahead = license(ALL, {
      mode: 'READ_ONLY',
      state: 'EXPIRED',
      message: "The license ended on 2027-12-31. (This server's clock is behind a time this installation has already seen.)",
    });
    ahead.details = { ...ahead.details!, clock: { recorded: '2028-12-13T02:00:00Z', checkedAs: '2028-12-12T02:00:00Z' } };
    let resetDone = false;
    const fetchMock = mockApi(admin, {
      '/api/license': () => ({ status: 200, body: resetDone ? license() : ahead }),
      '/api/admin/license/clock-reset': (method: string) => {
        if (method !== 'POST') return undefined;
        resetDone = true;
        return {
          status: 200,
          body: {
            reset: true,
            recorded: '2028-12-13T02:00:00Z',
            now: '2026-12-13T02:00:00Z',
            message: 'The recorded time is now 2026-12-13T02:00:00Z: licenses are checked against the clock again.',
            license: license(),
          },
        };
      },
    });
    renderAt('/admin/license');
    expect(await screen.findByText("Licenses are checked as of an earlier date than the server's clock")).toBeInTheDocument();
    expect(screen.getByText(/recorded 2028-12-13 as the latest time it has seen/)).toBeInTheDocument();
    expect(screen.getByText(/licenses are checked as of 2028-12-12/)).toBeInTheDocument();

    const user = userEvent.setup();
    await user.click(screen.getByRole('button', { name: 'Reset the recorded time' }));
    const dialog = await screen.findByRole('dialog');
    // Nothing is sent until the administrator confirms.
    expect(fetchMock.mock.calls.some(([u]) => u === '/api/admin/license/clock-reset')).toBe(false);
    await user.click(within(dialog).getByRole('button', { name: 'Reset' }));
    expect(await screen.findByText('The recorded time is now 2026-12-13T02:00:00Z: licenses are checked against the clock again.')).toBeInTheDocument();
    const post = fetchMock.mock.calls.filter(([u, i]) => u === '/api/admin/license/clock-reset' && i?.method === 'POST');
    expect(post).toHaveLength(1);
    await waitFor(() => expect(screen.queryByText("Licenses are checked as of an earlier date than the server's clock")).not.toBeInTheDocument());
  });

  it('shows nothing when licenses are checked against the clock', async () => {
    mockApi(admin, { '/api/license': license() });
    renderAt('/admin/license');
    expect(await screen.findByText('2,500 directory users')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Reset the recorded time' })).not.toBeInTheDocument();
  });
});

describe('banners', () => {
  it('shows the evaluation banner to everyone', async () => {
    mockApi(alice, { '/api/license': { ...license(), evaluation: true, details: undefined } });
    renderAt('/');
    expect(await screen.findByText('Evaluation license: not for production use.')).toBeInTheDocument();
  });

  it('reminds administrators to renew, and says when the portal is read-only', async () => {
    mockApi(admin, { '/api/license': license(ALL, { renewalWarning: true, daysLeft: 12 }) });
    const first = renderAt('/');
    expect(await screen.findByText(/The license expires in 12 days\./)).toBeInTheDocument();
    first.unmount();

    mockApi(alice, {
      '/api/license': { ...license(), mode: 'READ_ONLY', state: 'EXPIRED', message: 'This license expired on 2026-01-01.', details: undefined },
    });
    renderAt('/');
    expect(await screen.findByText(/The portal is read-only: This license expired on 2026-01-01\./)).toBeInTheDocument();
    expect(screen.queryByText(/Renew it/)).not.toBeInTheDocument();
  });
});

describe('license menu entry (ENS_LICENSE_MENU_VISIBLE)', () => {
  const navLinks = async () => {
    const nav = await screen.findByRole('navigation');
    await within(nav).findByRole('link', { name: 'Audit log' });
    return nav;
  };

  it('is in the menu by default and with true', async () => {
    mockApi(admin, { '/api/license': license() });
    const first = renderAt('/');
    expect(within(await navLinks()).getByRole('link', { name: 'License' })).toHaveAttribute('href', '/admin/license');
    first.unmount();

    mockApi(admin, { '/api/license': license(ALL, { menuVisible: true }) });
    renderAt('/');
    expect(within(await navLinks()).getByRole('link', { name: 'License' })).toHaveAttribute('href', '/admin/license');
  });

  it('is left out with false; the rest of the menu and the license line stay', async () => {
    mockApi(admin, { '/api/license': license(ALL, { menuVisible: false }) });
    renderAt('/');
    const nav = await navLinks();
    expect(within(nav).queryByRole('link', { name: 'License' })).not.toBeInTheDocument();
    expect(within(nav).getByRole('link', { name: 'Integrations' })).toBeInTheDocument();
    expect(within(nav).getByRole('link', { name: 'Permissions' })).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'License' })).not.toBeInTheDocument();
    expect(screen.getByText('Licensed to Acme Corp until 2027-12-31')).toBeInTheDocument();
  });

  it('with false, the license page still opens at its address, for administrators only', async () => {
    mockApi(admin, { '/api/license': license(ALL, { menuVisible: false }) });
    const first = renderAt('/admin/license');
    expect(await screen.findByRole('heading', { name: 'License' })).toBeInTheDocument();
    expect(screen.getByLabelText('Installation id')).toHaveTextContent('DP-7F3K-29QD');
    expect(screen.getByLabelText('License file')).toBeInTheDocument();
    first.unmount();

    mockApi(alice, { '/api/license': license(ALL, { menuVisible: false, details: undefined }) });
    renderAt('/admin/license');
    expect(await screen.findByRole('heading', { name: 'Administrators only' })).toBeInTheDocument();
  });

  it('with false, administrators are still sent to the license screen when there is no license, and its link stays', async () => {
    mockApi(admin, { '/api/license': { ...unlicensed(), menuVisible: false } });
    renderAt('/d/staff');
    expect(await screen.findByText('This portal is not licensed')).toBeInTheDocument();
    expect(screen.getByTestId('path')).toHaveTextContent('/admin/license');
    const nav = screen.getByRole('navigation', { name: 'Administration' });
    expect(within(nav).getAllByRole('link').map((l) => l.textContent?.trim())).toEqual(['License', 'Audit log']);
    expect(within(nav).getByRole('link', { name: 'License' })).toHaveAttribute('href', '/admin/license');
  });

  it('with false, the renewal reminder and the read-only notice still link to the license screen', async () => {
    mockApi(admin, { '/api/license': license(ALL, { menuVisible: false, renewalWarning: true, daysLeft: 12 }) });
    const first = renderAt('/');
    expect(await screen.findByRole('link', { name: 'Renew it' })).toHaveAttribute('href', '/admin/license');
    first.unmount();

    mockApi(admin, {
      '/api/license': license(ALL, { menuVisible: false, mode: 'READ_ONLY', state: 'EXPIRED', message: 'This license expired on 2026-01-01.' }),
    });
    renderAt('/');
    expect(await screen.findByRole('link', { name: 'Install a renewed license' })).toHaveAttribute('href', '/admin/license');
  });
});
