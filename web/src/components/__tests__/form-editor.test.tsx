import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { lintForm } from '@dsp/shared';
import type { FormInput } from '../../api/hooks';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * The form editor: emptying a required setting of a directory-search drop-down keeps the editor
 * (P2-FEC-01), and what the server warns about on save is shown (P2-FEP-06).
 */

const admin = { username: 'admin', dn: 'uid=admin,dc=x', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password', directory: 'default' };
const features = ['directory-editor', 'self-service-profile', 'form-builder'].map((id) => ({ id, enabled: true }));
const person = {
  id: 'form-person',
  name: 'Person',
  objectClasses: ['inetOrgPerson'],
  rdnAttribute: 'uid',
  fields: [
    { id: 'f1', attribute: 'uid', label: 'Login', widget: 'text' },
    {
      id: 'f2',
      attribute: 'manager',
      label: 'Manager',
      widget: 'dropdown',
      dropdown: { type: 'ldap', baseDn: 'ou=people,dc=x', scope: 'sub', filter: '(objectClass=person)', valueAttribute: 'dn', labelAttribute: 'cn' },
    },
  ],
  createdAt: '',
  updatedAt: '2026-12-01T09:00:00Z',
};

// A class to start a new form from (?class=device): one required attribute, which names the entry.
const schema = {
  attributeTypes: [{ oid: '2.5.4.3', names: ['cn'], singleValue: false, noUserModification: false, source: 'server', syntax: '1.3.6.1.4.1.1466.115.121.1.15' }],
  objectClasses: [
    { oid: '2.5.6.0', names: ['top'], sup: [], kind: 'abstract', must: [], may: [], source: 'server' },
    { oid: '2.5.6.14', names: ['device'], sup: ['top'], kind: 'structural', must: ['cn'], may: [], source: 'server' },
  ],
};

function server(saveWarnings: string[] = []) {
  const saves: { method: string; path: string; body: FormInput }[] = [];
  const list: unknown[] = [person];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init?: RequestInit) => {
      const path = url.split('?')[0];
      const method = init?.method ?? 'GET';
      const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
      if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
      if (path === '/api/info') return json({ mode: 'ldap', connected: true, version: '1', baseDn: 'dc=x' });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
      if (path === '/api/admin/schema') return json({ merged: schema, custom: { attributeTypes: [], objectClasses: [] } });
      if (path === '/api/admin/forms/preview-options') return json({ options: [], truncated: false, filter: '', durationMs: 1, error: null });
      if (path === '/api/admin/forms' && method === 'POST') {
        const body = JSON.parse(String(init!.body)) as FormInput;
        saves.push({ method, path, body });
        const created = { ...body, id: 'form-new', createdAt: '2026-12-01T10:00:00Z', updatedAt: '2026-12-01T10:00:00Z' };
        list.push(created);
        return json({ form: created, warnings: saveWarnings }, 201);
      }
      if (path.startsWith('/api/admin/forms/') && method === 'PUT') {
        const body = JSON.parse(String(init!.body)) as FormInput;
        saves.push({ method, path, body });
        return json({ form: { ...person, ...body }, warnings: saveWarnings });
      }
      if (path === '/api/admin/forms') return json(list);
      return json([]);
    }),
  );
  return saves;
}

function Where() {
  return <div data-testid="path">{useLocation().pathname}</div>;
}

const open = (path: string, state?: unknown) =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={[state === undefined ? path : { pathname: path, state }]}>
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

describe('the form editor', () => {
  it('keeps the form when a directory search loses its search base or stored value', async () => {
    const saves = server();
    const user = userEvent.setup();
    open('/admin/forms/form-person');
    await user.click(await screen.findByRole('button', { name: /Manager/ }));

    await user.clear(await screen.findByLabelText('Search base'));
    // The editor is still there and says what is missing; before, it was replaced by the error page.
    expect(await screen.findByText('Drop down "Manager" needs a search base')).toBeInTheDocument();
    expect(screen.queryByText(/Something went wrong/)).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Save form' })).toBeDisabled();
    await user.type(screen.getByLabelText('Search base'), 'ou=staff,dc=x');
    await waitFor(() => expect(screen.queryByText('Drop down "Manager" needs a search base')).not.toBeInTheDocument());

    await user.clear(screen.getByLabelText('Stored value'));
    expect(await screen.findByText('Drop down "Manager" needs a value attribute')).toBeInTheDocument();
    await user.type(screen.getByLabelText('Stored value'), 'uid');
    // The filter and the label may be emptied too.
    await user.clear(screen.getByLabelText('Filter'));
    await user.clear(screen.getByLabelText('Displayed label'));
    expect(screen.getByLabelText(/Form name/)).toHaveValue('Person');
    expect(screen.getByLabelText('Search base')).toHaveValue('ou=staff,dc=x');
    // What is saved keeps every required setting, the emptied ones as empty text.
    await user.click(screen.getByRole('button', { name: 'Save form' }));
    await waitFor(() => expect(saves).toHaveLength(1));
    expect(saves[0].body.fields[1].dropdown).toEqual({ type: 'ldap', baseDn: 'ou=staff,dc=x', scope: 'sub', filter: '', valueAttribute: 'uid', labelAttribute: '' });
  });

  it('shows what the server warned about when the form was saved', async () => {
    const warning = '"mail" is editable in self service, but "Staff" finds a user\'s own entry by it: a user could claim another entry, so self service there is refused until the field is not self-editable';
    const saves = server([warning]);
    const user = userEvent.setup();
    open('/admin/forms/form-person');
    await user.type(await screen.findByLabelText('Description'), 'People');
    await user.click(screen.getByRole('button', { name: 'Save form' }));

    expect(await screen.findByText(warning)).toBeInTheDocument();
    expect(screen.getByText('Warnings from the last save')).toBeInTheDocument();
    expect(await screen.findByText(/saved, with a warning/)).toBeInTheDocument();
    expect(saves).toHaveLength(1);
  });

  it("shows a new form's save warnings on the page it then opens", async () => {
    const saves = server(['The server noticed something']);
    const user = userEvent.setup();
    open('/admin/forms/new?class=device');
    expect(await screen.findByLabelText(/Form name/)).toHaveValue('Device');
    await user.click(screen.getByRole('button', { name: 'Save form' }));
    await waitFor(() => expect(saves).toHaveLength(1));
    expect(saves[0].method).toBe('POST');
    // On the new form's own page, which is a fresh editor.
    await waitFor(() => expect(screen.getByTestId('path')).toHaveTextContent('/admin/forms/form-new'));
    await waitFor(() => expect(screen.getByText('The server noticed something')).toBeInTheDocument());
    expect(screen.getByText('Edit form: Device')).toBeInTheDocument();
  });

  // The history entry keeps its state through a reload and Back: the page is opened with what a save left there.
  it('shows carried warnings only for the form as that save left it', async () => {
    server();
    const first = open('/admin/forms/form-person', { savedWarnings: ['About the form as saved'], savedAt: person.updatedAt });
    expect(await screen.findByText('About the form as saved')).toBeInTheDocument();
    expect(screen.getByText('Warnings from the last save')).toBeInTheDocument();
    first.unmount();

    // Saved again since (the form's time moved on): the old warnings are about a form that no longer is.
    open('/admin/forms/form-person', { savedWarnings: ['About an earlier version'], savedAt: '2026-11-30T08:00:00Z' });
    expect(await screen.findByLabelText(/Form name/)).toHaveValue('Person');
    expect(screen.queryByText('About an earlier version')).not.toBeInTheDocument();
    expect(screen.queryByText('Warnings from the last save')).not.toBeInTheDocument();
  });

  it('says nothing more when the server has no warnings', async () => {
    server([]);
    const user = userEvent.setup();
    open('/admin/forms/form-person');
    await user.type(await screen.findByLabelText('Description'), 'People');
    await user.click(screen.getByRole('button', { name: 'Save form' }));
    expect(await screen.findByText('Form “Person” saved')).toBeInTheDocument();
    expect(screen.queryByText('Warnings from the last save')).not.toBeInTheDocument();
  });
});

describe('the form check', () => {
  it('reports a directory search without a search base or stored value instead of failing', () => {
    const form = {
      name: 'Person',
      objectClasses: ['inetOrgPerson'],
      rdnAttribute: 'uid',
      fields: [
        { id: 'f1', attribute: 'uid', label: 'Login', widget: 'text' },
        // As a stored or imported form may have it: the keys are missing.
        { id: 'f2', attribute: 'manager', label: 'Manager', widget: 'dropdown', dropdown: { type: 'ldap', scope: 'sub', filter: '', labelAttribute: 'cn' } },
      ],
    } as unknown as FormInput;
    expect(lintForm(form, undefined).errors).toEqual(expect.arrayContaining(['Drop down "Manager" needs a search base', 'Drop down "Manager" needs a value attribute']));
  });
});
