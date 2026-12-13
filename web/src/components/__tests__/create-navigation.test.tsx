import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * FE-09: saving a new directory definition opens its editor at once. The editor's page looks the
 * definition up in the cached list; before, the list still lacked it until it was read again, and
 * the page showed "Definition not found" meanwhile (here, as long as that read is held back).
 */

const admin = { username: 'admin', dn: 'uid=admin,dc=x', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password', directory: 'default' };
const features = ['directory-editor', 'self-service-profile', 'form-builder'].map((id) => ({ id, enabled: true }));
const form = { id: 'form-person', name: 'Person', objectClasses: ['inetOrgPerson'], rdnAttribute: 'uid', fields: [{ id: 'f1', attribute: 'cn', label: 'Name', widget: 'text' }] };
const definition = (id: string, name: string, slug: string) => ({
  id, name, slug, formId: 'form-person', baseDn: 'dc=corp,dc=example', scope: 'one', mode: 'readwrite', everyoneCanRead: false,
  listAttributes: ['cn'], searchAttributes: [], titleAttribute: 'cn', createContainers: [], selfMatch: { type: 'none' }, createdAt: '', updatedAt: '', directory: 'default',
});

function server() {
  const list = [definition('def-staff', 'Staff', 'staff')];
  let listReads = 0;
  let release: () => void = () => undefined;
  const held = new Promise<void>((r) => (release = r));
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init?: RequestInit) => {
      const path = url.split('?')[0];
      const method = init?.method ?? 'GET';
      const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
      if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
      if (path === '/api/info') return json({ mode: 'ldap', connected: true, version: '1', baseDn: 'dc=corp,dc=example' });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
      if (path === '/api/admin/forms') return json([form]);
      if (path === '/api/admin/schema') return json({ merged: { attributeTypes: [], objectClasses: [] }, custom: { attributeTypes: [], objectClasses: [] } });
      if (path === '/api/admin/definitions' && method === 'POST') {
        const created = { ...definition('def-new', 'Lab people', 'lab-people'), ...JSON.parse(String(init!.body)), id: 'def-new' };
        list.push(created);
        return json(created, 201);
      }
      if (path === '/api/admin/definitions') {
        // The read after the save is held back until the test releases it.
        if (++listReads > 1) await held;
        return json(list);
      }
      return json([]);
    }),
  );
  return { release };
}

function Where() {
  return <div data-testid="path">{useLocation().pathname}</div>;
}

afterEach(() => vi.unstubAllGlobals());

describe('saving a new directory definition', () => {
  it('opens its editor without a "not found" in between', async () => {
    const api = server();
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/admin/definitions/new']}>
          <ToastProvider>
            <AuthProvider>
              <App />
              <Where />
            </AuthProvider>
          </ToastProvider>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    fireEvent.change(await screen.findByLabelText(/^Name/), { target: { value: 'Lab people' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(screen.getByTestId('path')).toHaveTextContent('/admin/definitions/def-new'));
    // The list is still being read again: the editor shows the new definition all the same.
    expect(await screen.findByLabelText(/^Name/)).toHaveValue('Lab people');
    expect(screen.queryByText('Definition not found')).not.toBeInTheDocument();
    api.release();
    await waitFor(() => expect(screen.getByLabelText(/^Name/)).toHaveValue('Lab people'));
    expect(screen.queryByText('Definition not found')).not.toBeInTheDocument();
  });
});
