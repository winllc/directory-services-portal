import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { DnBrowser } from '../DnBrowser';

/*
 * The directory browser's "Up" stays within its base DN, compared as DNs rather than as text
 * (FE-12): a base written with other spacing or case, or a multi-valued RDN in the other order,
 * is still the base.
 */

afterEach(() => vi.unstubAllGlobals());

function browse() {
  const asked: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) => {
      const u = new URL(url, 'http://x');
      if (u.pathname === '/api/info') return new Response(JSON.stringify({ baseDn: 'dc=example,dc=com' }), { status: 200 });
      asked.push(u.searchParams.get('base') ?? '');
      return new Response(JSON.stringify({ base: u.searchParams.get('base'), children: [] }), { status: 200 });
    }),
  );
  return asked;
}

function show(initial: string, rootDn: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <DnBrowser open initial={initial} rootDn={rootDn} onSelect={() => {}} onClose={() => {}} />
    </QueryClientProvider>,
  );
}

describe('DnBrowser', () => {
  /*
   * P2-FEC-16: the server lists a container's first 500 children and says when there are more;
   * the browser showed the 500 as if they were all.
   */
  it('says when a container has more children than it lists', async () => {
    const child = (n: number) => ({ dn: `ou=unit${n},dc=example,dc=com`, name: `unit${n}`, objectClasses: ['organizationalUnit'] });
    const answer = (truncated: boolean) =>
      vi.stubGlobal(
        'fetch',
        vi.fn(async (url: string) =>
          new URL(url, 'http://x').pathname === '/api/info'
            ? new Response(JSON.stringify({ baseDn: 'dc=example,dc=com' }), { status: 200 })
            : new Response(JSON.stringify({ base: 'dc=example,dc=com', children: [child(1), child(2), child(3)], truncated }), { status: 200 }),
        ),
      );
    answer(true);
    show('dc=example,dc=com', 'dc=example,dc=com');
    expect(await screen.findByText('Only the first 3 entries are shown; this container has more.')).toHaveAttribute('role', 'status');
    cleanup();

    // A complete list has no such note.
    answer(false);
    show('dc=example,dc=com', 'dc=example,dc=com');
    await screen.findByText('unit3');
    expect(screen.queryByText(/^Only the first/)).toBeNull();
  });

  it('offers no way up from the base, however the base is written', async () => {
    browse();
    show('DC=Example, dc=COM', 'dc=example,dc=com');
    await screen.findByText('No child entries.');
    expect(screen.queryByRole('button', { name: 'Up' })).toBeNull();
  });

  it('treats a multi-valued RDN in either order as the same base', async () => {
    browse();
    show('ou=a+cn=b,dc=example,dc=com', 'cn=b+ou=a,dc=example,dc=com');
    await screen.findByText('No child entries.');
    expect(screen.queryByRole('button', { name: 'Up' })).toBeNull();
  });

  it('goes up one level at a time and stops at the base', async () => {
    const asked = browse();
    show('cn=jane,ou=people,dc=example,dc=com', 'dc=example, dc=com');
    fireEvent.click(await screen.findByRole('button', { name: 'Up' }));
    await waitFor(() => expect(asked).toContain('ou=people,dc=example,dc=com'));
    fireEvent.click(await screen.findByRole('button', { name: 'Up' }));
    await waitFor(() => expect(asked).toContain('dc=example,dc=com'));
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Up' })).toBeNull());
  });

  it('offers no way up from outside the base', async () => {
    browse();
    show('ou=other,o=elsewhere', 'dc=example,dc=com');
    await screen.findByText('No child entries.');
    expect(screen.queryByRole('button', { name: 'Up' })).toBeNull();
  });
});
