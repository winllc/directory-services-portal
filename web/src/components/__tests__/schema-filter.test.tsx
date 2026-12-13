import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import type { AttributeTypeDef, ObjectClassDef } from '@dsp/shared';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { ToastProvider } from '../ui';

/*
 * FE-11: the schema page's filter, now sorted once per schema and filtered a step behind the typed
 * text (useDeferredValue), still matches names, OIDs and descriptions, keeps the source filter, and
 * applies to the tab that is open.
 */

const admin = { username: 'admin', dn: 'uid=admin,dc=example,dc=com', displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
const features = ['directory-editor', 'form-builder', 'schema-transfer'].map((id) => ({ id, enabled: true }));

const attr = (names: string[], oid: string, desc: string, source: 'server' | 'custom' = 'server'): AttributeTypeDef => ({
  oid,
  names,
  desc,
  syntax: '1.3.6.1.4.1.1466.115.121.1.15',
  singleValue: false,
  noUserModification: false,
  source,
});
const cls = (name: string, oid: string, kind: ObjectClassDef['kind'], sup: string[], source: 'server' | 'custom' = 'server'): ObjectClassDef => ({
  oid,
  names: [name],
  sup,
  kind,
  must: [],
  may: [],
  source,
});

// Deliberately out of order: the page sorts by name.
const attributeTypes = [
  attr(['mail', 'rfc822Mailbox'], '0.9.2342.19200300.100.1.3', 'RFC1274: RFC822 Mailbox'),
  attr(['cn', 'commonName'], '2.5.4.3', 'Common name'),
  attr(['labBadge'], '1.3.6.1.4.1.99999.1.1', 'Lab door badge', 'custom'),
  attr(['employeeNumber'], '2.16.840.1.113730.3.1.3', 'Numeric or alphanumeric identifier'),
];
const objectClasses = [
  cls('person', '2.5.6.6', 'STRUCTURAL', ['top']),
  cls('labMember', '1.3.6.1.4.1.99999.2.1', 'AUXILIARY', ['top'], 'custom'),
  cls('inetOrgPerson', '2.16.840.1.113730.3.2.2', 'STRUCTURAL', ['person']),
];

function server() {
  const json = (body: unknown) => new Response(JSON.stringify(body), { status: 200 });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string) => {
      const path = new URL(input, 'http://localhost').pathname;
      if (path === '/api/auth/me') return json({ user: admin, consentRequired: false });
      if (path === '/api/info') return json({ mode: 'memory', connected: true, version: '1' });
      if (path === '/api/license') return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
      if (path === '/api/admin/schema') {
        return json({
          merged: { attributeTypes, objectClasses },
          custom: { attributeTypes: attributeTypes.filter((a) => a.source === 'custom'), objectClasses: objectClasses.filter((c) => c.source === 'custom') },
          server: { subschemaDn: 'cn=subschema', attributeTypes: 3, objectClasses: 2 },
        });
      }
      return json([]);
    }),
  );
}

const renderSchema = () =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={['/admin/schema']}>
        <ToastProvider>
          <AuthProvider>
            <App />
          </AuthProvider>
        </ToastProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  );

/** The names shown in the open tab's list, in order. */
const names = (region: string) =>
  within(screen.getByRole('region', { name: region }))
    .queryAllByRole('row')
    .map((r) => r.querySelector('strong')?.textContent)
    .filter(Boolean);

afterEach(() => vi.unstubAllGlobals());

describe('the schema filter', () => {
  it('matches names, OIDs and descriptions in the open tab, with the source filter', async () => {
    server();
    const user = userEvent.setup();
    renderSchema();
    await screen.findByRole('region', { name: 'Object classes' });
    expect(names('Object classes')).toEqual(['inetOrgPerson', 'labMember', 'person']);

    const box = screen.getByLabelText('Filter schema');
    await user.type(box, 'PERSON');
    await waitFor(() => expect(names('Object classes')).toEqual(['inetOrgPerson', 'person']));

    // The filter carries over to the other tab, and applies to its list.
    await user.clear(box);
    await user.type(box, 'lab');
    await waitFor(() => expect(names('Object classes')).toEqual(['labMember']));
    await user.click(screen.getByRole('tab', { name: /Attribute types/ }));
    await waitFor(() => expect(names('Attribute types')).toEqual(['labBadge']));

    // By OID, and by description.
    await user.clear(box);
    await user.type(box, '2.5.4.3');
    await waitFor(() => expect(names('Attribute types')).toEqual(['cn']));
    await user.clear(box);
    await user.type(box, 'mailbox');
    await waitFor(() => expect(names('Attribute types')).toEqual(['mail']));

    // Nothing matches: the list says so.
    await user.type(box, 'zzz');
    expect(await screen.findByText('No matches.')).toBeInTheDocument();

    // The source filter, with no text: the custom attribute only; then all, sorted.
    await user.clear(box);
    await user.selectOptions(screen.getByLabelText('Source'), 'custom');
    await waitFor(() => expect(names('Attribute types')).toEqual(['labBadge']));
    await user.selectOptions(screen.getByLabelText('Source'), 'all');
    await waitFor(() => expect(names('Attribute types')).toEqual(['cn', 'employeeNumber', 'labBadge', 'mail']));

    // Choosing a row shows it.
    await user.click(screen.getByText('employeeNumber'));
    expect(await screen.findByRole('heading', { name: 'employeeNumber' })).toBeInTheDocument();
  });
});
