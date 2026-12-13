import { lazy, type ComponentType } from 'react';

/**
 * Thrown when a page's code could not be fetched: usually the portal was updated since this tab
 * loaded it (the old version's files are gone), or the connection was lost.
 */
export class PageLoadError extends Error {
  constructor(cause: unknown) {
    super(cause instanceof Error ? cause.message : String(cause));
    this.name = 'PageLoadError';
  }
}

const RELOADED_AT = 'dsp.pageReloadedAt';
/** At most one automatic reload a minute: a server that is really down shows the error instead. */
const RELOAD_GUARD_MS = 60_000;

/**
 * Reloads the tab to pick up the current version, unless it did so within the last minute, the
 * browser is offline, or there is no session storage to remember the reload by. True when it
 * reloads.
 */
export function reloadForNewVersion(reload: () => void = () => window.location.reload()): boolean {
  if (typeof navigator !== 'undefined' && navigator.onLine === false) return false;
  try {
    const last = Number(window.sessionStorage.getItem(RELOADED_AT)) || 0;
    if (Date.now() - last < RELOAD_GUARD_MS) return false;
    window.sessionStorage.setItem(RELOADED_AT, String(Date.now()));
  } catch {
    return false;
  }
  reload();
  return true;
}

/**
 * A page whose code is fetched the first time it is shown (FE-07), so that what every user
 * downloads first leaves out the administration and metrics pages. When the fetch fails, the tab
 * reloads once (the new version's index.html names the current files); otherwise the page's
 * error boundary (PageFrame) offers a reload.
 */
export function lazyPage<P extends object>(load: () => Promise<ComponentType<P>>, reload?: () => void) {
  return lazy(async () => {
    let page: ComponentType<P>;
    try {
      page = await load();
    } catch (e) {
      if (reloadForNewVersion(reload)) return new Promise<never>(() => {});
      throw new PageLoadError(e);
    }
    return { default: page };
  });
}
