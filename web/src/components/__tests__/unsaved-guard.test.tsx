import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { Link, MemoryRouter, Route, Routes, useLocation } from 'react-router-dom';
import { useState } from 'react';
import { App } from '../../App';
import { AuthProvider } from '../../lib/auth';
import { UnsavedGuard, useUnsaved } from '../UnsavedGuard';
import { ToastProvider } from '../ui';

/*
 * P2-FEP-17: an editor with changes that were not saved was left without a question: by a click on
 * the menu or on a notification's link, and by closing or reloading the tab.
 */

/** Whether the browser would ask before the tab is closed or reloaded. */
function asksBeforeUnload() {
  const e = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(e);
  return e.defaultPrevented;
}

function Where() {
  const location = useLocation();
  return <div data-testid="url">{location.pathname + location.search}</div>;
}
const url = () => screen.getByTestId('url').textContent;
const dialog = () => screen.queryByRole('dialog', { name: 'Leave without saving?' });

afterEach(() => vi.unstubAllGlobals());

describe('the guard of unsaved changes', () => {
  /** An editor of one text, with links as a page has them. */
  function Editor() {
    const [text, setText] = useState('as saved');
    const unsaved = useUnsaved(text);
    return (
      <>
        <UnsavedGuard dirty={unsaved.dirty} />
        <input aria-label="Text" value={text} onChange={(e) => setText(e.target.value)} />
        <button onClick={() => unsaved.saved(text)}>Save</button>
        <Link to="/elsewhere?x=1">Elsewhere</Link>
        <Link to="/edit">This page</Link>
        <a href="#main">Skip to main content</a>
        <a href="/help" target="_blank" rel="noreferrer">
          Help
        </a>
        <a href="https://example.org/">Another site</a>
      </>
    );
  }
  const open = () =>
    render(
      <MemoryRouter initialEntries={['/edit']}>
        <Where />
        <Routes>
          <Route path="/edit" element={<Editor />} />
          <Route path="/elsewhere" element={<p>Elsewhere it is</p>} />
        </Routes>
      </MemoryRouter>,
    );
  const type = (text: string) => fireEvent.change(screen.getByLabelText('Text'), { target: { value: text } });
  /** A click on a link, as the browser reports it. */
  const follow = (name: string, init: MouseEventInit = {}) => fireEvent.click(screen.getByRole('link', { name }), { button: 0, ...init });

  it('lets an editor without changes be left', () => {
    open();
    expect(asksBeforeUnload()).toBe(false);
    follow('Elsewhere');
    expect(url()).toBe('/elsewhere?x=1');
    expect(dialog()).toBeNull();
  });

  it('has the browser ask before the tab is closed or reloaded', () => {
    open();
    type('changed');
    expect(asksBeforeUnload()).toBe(true);
    // Back as it was, or saved: nothing to lose.
    type('as saved');
    expect(asksBeforeUnload()).toBe(false);
    type('changed');
    fireEvent.click(screen.getByText('Save'));
    expect(asksBeforeUnload()).toBe(false);
  });

  it('asks before a link of the application is followed, and stays or leaves as answered', () => {
    open();
    type('changed');
    follow('Elsewhere');
    expect(url()).toBe('/edit');
    expect(dialog()).toHaveTextContent('The changes you made on this page are not saved.');

    fireEvent.click(within(dialog()!).getByRole('button', { name: 'Cancel' }));
    expect(dialog()).toBeNull();
    expect(url()).toBe('/edit');
    expect(screen.getByLabelText('Text')).toHaveValue('changed');

    follow('Elsewhere');
    fireEvent.click(within(dialog()!).getByRole('button', { name: 'Leave without saving' }));
    expect(url()).toBe('/elsewhere?x=1');
    expect(screen.getByText('Elsewhere it is')).toBeInTheDocument();
    // Gone with its editor: the next page is not guarded.
    expect(asksBeforeUnload()).toBe(false);
  });

  it('does not ask for links that leave the page as it is', () => {
    open();
    type('changed');
    // What the browser would do with these links is not this test's (and not something jsdom can do).
    const stop = (e: Event) => e.preventDefault();
    document.addEventListener('click', stop);
    try {
      // The page itself, a place on it, another tab, a new tab by the keyboard, another site.
      for (const [name, init] of [['This page'], ['Skip to main content'], ['Help'], ['Elsewhere', { ctrlKey: true }], ['Another site']] as [string, MouseEventInit?][]) {
        follow(name, init);
        expect(dialog()).toBeNull();
      }
    } finally {
      document.removeEventListener('click', stop);
    }
    expect(url()).toBe('/edit');
  });
});

/*
 * Each editor of the application, opened with what the server has: not guarded until something is
 * changed, guarded from then on, and not after Save.
 */
describe('editors ask before unsaved changes are left', () => {
  const B = 'dc=example,dc=com';
  const ALICE = `uid=alice,ou=people,${B}`;
  const admin = { username: 'admin', dn: `uid=admin,${B}`, displayName: 'Ada Admin', groups: [], isAdmin: true, authMethod: 'password' };
  const features = ['directory-editor', 'self-service-profile', 'form-builder', 'metrics', 'data-analysis'].map((id) => ({ id, enabled: true }));
  const form = {
    id: 'form-person',
    name: 'Person',
    objectClasses: ['inetOrgPerson'],
    rdnAttribute: 'uid',
    createdAt: '',
    updatedAt: '',
    fields: [
      { id: 'f-uid', attribute: 'uid', label: 'Login', widget: 'text', multiValued: false, required: true, readOnly: false, selfEditable: false },
      { id: 'f-cn', attribute: 'cn', label: 'Full name', widget: 'text', multiValued: false, required: false, readOnly: false, selfEditable: false },
    ],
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
    createContainers: [B],
    selfMatch: { type: 'none' },
    createdAt: '',
    updatedAt: '',
    access: 'write',
  };
  const analysis = { id: 'an-1', name: 'Staff quality', type: 'quality', sources: [{ definitionId: 'def-staff' }], quality: { formRules: true, rules: [] }, createdAt: '', updatedAt: '' };
  const dashboard = { id: 'd1', name: 'Headcount', shared: true, widgets: [], createdAt: '', updatedAt: '' };
  const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

  function server() {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: string, init?: RequestInit) => {
        const path = new URL(input, 'http://localhost').pathname;
        // A save answers with what was sent.
        if (init?.method === 'PUT') {
          const sent = JSON.parse(String(init.body));
          return json(path.startsWith('/api/admin/forms/') ? { form: { ...form, ...sent }, warnings: [] } : { ...sent, id: path.split('/').pop() });
        }
        switch (path) {
          case '/api/auth/me':
            return json({ user: admin, consentRequired: false });
          case '/api/info':
            return json({ mode: 'memory', connected: true, version: '1', baseDn: B });
          case '/api/license':
            return json({ mode: 'FULL', state: 'VALID', message: '', evaluation: false, features });
          case '/api/admin/forms':
            return json([form]);
          case '/api/admin/schema':
            return json({ merged: { attributeTypes: [], objectClasses: [] }, custom: { attributeTypes: [], objectClasses: [] } });
          case '/api/admin/definitions':
          case '/api/definitions':
            return json([staff]);
          case '/api/admin/definition-names':
            return json([{ id: staff.id, slug: staff.slug, name: staff.name, baseDn: B, mode: 'readwrite', everyoneCanRead: false }]);
          case '/api/admin/directories':
            return json({ directories: [], multiDirectoryLicensed: false });
          case '/api/definitions/staff':
            return json({ definition: staff, form });
          case '/api/directories/def-staff/entry':
            return json({ dn: ALICE, attributes: { uid: ['alice'], cn: ['Alice Archer'] } });
          case '/api/admin/analysis/an-1':
            return json(analysis);
          case '/api/metrics/dashboards/d1':
            return json(dashboard);
          default:
            return json([]);
        }
      }),
    );
  }

  const openAt = (path: string) =>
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

  /** Opens an editor, changes its `field`, and checks the guard before and after. */
  async function changes(path: string, field: string | RegExp, value: string) {
    server();
    openAt(path);
    const input = await screen.findByLabelText(field);
    expect(asksBeforeUnload()).toBe(false);
    fireEvent.change(input, { target: { value } });
    expect(asksBeforeUnload()).toBe(true);
    // The menu is a way out too: asked, and the editor stays with what was typed.
    fireEvent.click(screen.getByRole('link', { name: 'Home' }), { button: 0 });
    fireEvent.click(within(await screen.findByRole('dialog', { name: 'Leave without saving?' })).getByRole('button', { name: 'Cancel' }));
    expect(url()).toBe(path);
    expect(screen.getByLabelText(field)).toHaveValue(value);
  }

  it('the form editor, until the form is saved', async () => {
    await changes('/admin/forms/form-person', /^Form name/, 'People');
    fireEvent.click(screen.getByRole('button', { name: 'Save form' }));
    await waitFor(() => expect(asksBeforeUnload()).toBe(false));
  });

  it("the directory definition's editor, until the definition is saved", async () => {
    await changes('/admin/definitions/def-staff', /^Name/, 'Employees');
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(asksBeforeUnload()).toBe(false));
  });

  it("an analysis's editor, until the analysis is saved", async () => {
    await changes('/admin/analysis/an-1', /^Name/, 'Staff data quality');
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(asksBeforeUnload()).toBe(false));
  });

  it('a new analysis, once something was entered', async () => {
    await changes('/admin/analysis/new', /^Name/, 'Staff data quality');
  });

  it("a dashboard's editor", async () => {
    await changes('/metrics/dashboards/d1/edit', /^Name/, 'Headcount by site');
  });

  it("an entry's form, and not after Cancel", async () => {
    await changes(`/d/staff/entry?dn=${encodeURIComponent(ALICE)}&edit=1`, /^Full name/, 'Alice A. Archer');
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(asksBeforeUnload()).toBe(false));
  });

  it('the form for a new entry', async () => {
    await changes('/d/staff/new', /^Full name/, 'Bob Baker');
  });

  it("not for what is typed into the form builder's preview", async () => {
    server();
    openAt('/admin/forms/form-person');
    fireEvent.click(await screen.findByRole('button', { name: 'Preview' }));
    const preview = (await screen.findByRole('button', { name: 'Validate' })).closest('form')!;
    fireEvent.change(within(preview).getByLabelText(/^Full name/), { target: { value: 'Trying it out' } });
    expect(asksBeforeUnload()).toBe(false);
  });
});
