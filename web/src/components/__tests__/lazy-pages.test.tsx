import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useState } from 'react';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { Link, MemoryRouter, Route, Routes, useSearchParams } from 'react-router-dom';
import { lazyPage } from '../../lib/lazyPage';
import { PageFrame } from '../PageFrame';

/*
 * Pages fetched on demand (FE-07): a spinner while a page's code loads; when it can't be fetched
 * (the portal was updated and the old version's files are gone), one reload, then a message with a
 * Reload button instead of a blank screen or a reload loop.
 */

const KEY = 'dsp.pageReloadedAt';

beforeEach(() => {
  window.sessionStorage.clear();
  vi.spyOn(console, 'error').mockImplementation(() => {});
});
afterEach(() => vi.restoreAllMocks());

function show(element: React.ReactNode, at = '/page') {
  render(
    <MemoryRouter initialEntries={[at]}>
      <Link to="/other">Other</Link>
      <PageFrame>
        <Routes>
          <Route path="/page" element={element} />
          <Route path="/other" element={<p>The other page</p>} />
        </Routes>
      </PageFrame>
    </MemoryRouter>,
  );
}

const gone = () => Promise.reject(new TypeError('Failed to fetch dynamically imported module: /assets/AuditPage-old.js'));

describe('pages fetched on demand', () => {
  it('shows a spinner while the page loads, then the page', async () => {
    let resolve!: (page: () => React.ReactElement) => void;
    const Page = lazyPage(() => new Promise<() => React.ReactElement>((r) => (resolve = r)));
    show(<Page />);
    expect(screen.getByRole('status')).toHaveTextContent('Loading…');
    await act(async () => resolve(() => <h1>Audit log</h1>));
    expect(await screen.findByRole('heading', { name: 'Audit log' })).toBeInTheDocument();
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
  });

  it("reloads the tab once when the page's code can't be fetched, and keeps the spinner meanwhile", async () => {
    const reload = vi.fn();
    const Page = lazyPage(gone, reload);
    show(<Page />);
    await act(async () => {});
    expect(reload).toHaveBeenCalledTimes(1);
    expect(Number(window.sessionStorage.getItem(KEY))).toBeGreaterThan(0);
    expect(screen.getByRole('status')).toHaveTextContent('Loading…');
    expect(screen.queryByText('This page could not be loaded')).not.toBeInTheDocument();
  });

  it('does not reload again within a minute: it says so and offers a reload', async () => {
    window.sessionStorage.setItem(KEY, String(Date.now() - 5_000));
    const reload = vi.fn();
    const Page = lazyPage(gone, reload);
    show(<Page />);
    expect(await screen.findByText('This page could not be loaded')).toBeInTheDocument();
    expect(screen.getByText(/may have been updated since this tab opened/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Reload' })).toBeInTheDocument();
    expect(reload).not.toHaveBeenCalled();
  });

  it('reloads again once the minute has passed', async () => {
    window.sessionStorage.setItem(KEY, String(Date.now() - 61_000));
    const reload = vi.fn();
    const Page = lazyPage(gone, reload);
    show(<Page />);
    await act(async () => {});
    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('does not reload while the browser is offline', async () => {
    vi.spyOn(window.navigator, 'onLine', 'get').mockReturnValue(false);
    const reload = vi.fn();
    const Page = lazyPage(gone, reload);
    show(<Page />);
    expect(await screen.findByText('This page could not be loaded')).toBeInTheDocument();
    expect(reload).not.toHaveBeenCalled();
  });

  it('shows an error thrown by a page in its place, and going to another page clears it', async () => {
    function Broken(): React.ReactElement {
      throw new Error('boom');
    }
    show(<Broken />);
    expect(await screen.findByText('Something went wrong on this page')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Other' })).toBeInTheDocument();
    fireEvent.click(screen.getByRole('link', { name: 'Other' }));
    expect(await screen.findByText('The other page')).toBeInTheDocument();
    expect(screen.queryByText('Something went wrong on this page')).not.toBeInTheDocument();
  });

  /*
   * P2-FEC-16: the message was cleared by another path only. A page that failed on what its
   * address held after the "?" kept the message when one went back to an address that works.
   */
  it('clears the message when only the query string changes, and leaves a working page alone', async () => {
    let mounted = 0;
    function Chart(): React.ReactElement {
      const [params] = useSearchParams();
      const [n] = useState(() => ++mounted);
      if (params.get('w') === 'bad') throw new Error('boom');
      return (
        <p>
          Chart {params.get('w')}, page {n}
        </p>
      );
    }
    render(
      <MemoryRouter initialEntries={['/page?w=good']}>
        <Link to="/page?w=bad">Bad</Link>
        <Link to="/page?w=good">Good</Link>
        <Link to="/page?w=other">Other</Link>
        <PageFrame>
          <Routes>
            <Route path="/page" element={<Chart />} />
          </Routes>
        </PageFrame>
      </MemoryRouter>,
    );
    expect(screen.getByText('Chart good, page 1')).toBeInTheDocument();
    // A page that works is not started anew by a change of its query string.
    fireEvent.click(screen.getByRole('link', { name: 'Other' }));
    expect(screen.getByText('Chart other, page 1')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('link', { name: 'Bad' }));
    expect(await screen.findByText('Something went wrong on this page')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('link', { name: 'Good' }));
    expect(await screen.findByText(/^Chart good, page \d$/)).toBeInTheDocument();
    expect(screen.queryByText('Something went wrong on this page')).not.toBeInTheDocument();
  });
});
