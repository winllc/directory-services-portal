import { useEffect, useMemo, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { ConfirmDialog } from './ui';

/**
 * Asks before changes that were not saved are thrown away (P2-FEP-17). An editor with unsaved work
 * was left without a question by a click on the menu, on the "View" link of a notification (which
 * appears on its own while one types), by closing or reloading the tab, and by the reload that
 * follows a new release.
 *
 * - Closing or reloading the tab, or another address: the browser asks, in its own words.
 * - A link of the application: asked here; "Leave" then goes where the link led.
 *
 * Not covered: the browser's Back and Forward buttons. The application's router has no way to hold
 * those back, and what an editor itself does on Save or Cancel is its own (those are not links).
 */
export function UnsavedGuard({ dirty }: { dirty: boolean }) {
  const navigate = useNavigate();
  const location = useLocation();
  const here = location.pathname + location.search;
  const [leavingFor, setLeavingFor] = useState<string | null>(null);

  useEffect(() => {
    if (!dirty) return;
    const beforeUnload = (e: BeforeUnloadEvent) => {
      e.preventDefault();
      // Browsers that do not ask on preventDefault alone.
      e.returnValue = '';
    };
    // Before the link's own handling (the router's), which then does nothing with a click that was cancelled.
    const click = (e: MouseEvent) => {
      if (e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
      const link = (e.target as Element | null)?.closest?.('a[href]') as HTMLAnchorElement | null;
      // Not links that leave the page as it is: another tab, a download, a place on this page, another site (or mailto:).
      if (!link || (link.target && link.target !== '_self') || link.hasAttribute('download')) return;
      if (link.getAttribute('href')!.startsWith('#') || link.origin !== window.location.origin) return;
      const to = link.pathname + link.search + link.hash;
      if (link.pathname + link.search === here) return;
      e.preventDefault();
      setLeavingFor(to);
    };
    window.addEventListener('beforeunload', beforeUnload);
    document.addEventListener('click', click, true);
    return () => {
      window.removeEventListener('beforeunload', beforeUnload);
      document.removeEventListener('click', click, true);
    };
  }, [dirty, here]);

  return (
    <ConfirmDialog
      open={leavingFor !== null}
      title="Leave without saving?"
      message="The changes you made on this page are not saved. If you leave now, they are lost."
      confirmLabel="Leave without saving"
      onCancel={() => setLeavingFor(null)}
      onConfirm={() => {
        const to = leavingFor;
        setLeavingFor(null);
        if (to) navigate(to);
      }}
    />
  );
}

/**
 * Whether what an editor holds differs from what it started with or last saved. `saved(value)`
 * makes `value` (what was sent) the state to compare with from then on.
 */
export function useUnsaved<T>(value: T): { dirty: boolean; saved: (value: T) => void } {
  const [baseline, setBaseline] = useState(() => JSON.stringify(value));
  const now = useMemo(() => JSON.stringify(value), [value]);
  return { dirty: now !== baseline, saved: (v) => setBaseline(JSON.stringify(v)) };
}
