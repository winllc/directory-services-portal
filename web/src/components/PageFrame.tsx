import { Component, Suspense, type ReactNode } from 'react';
import { useLocation } from 'react-router-dom';
import { RotateCw } from 'lucide-react';
import { PageLoadError } from '../lib/lazyPage';
import { Button, EmptyState, Spinner } from './ui';

type BoundaryProps = { resetKey: string; children: ReactNode; wholeApp?: boolean };
type BoundaryState = { error: unknown; resetKey: string };

/**
 * Catches what a page throws while it renders, including a page whose code could not be fetched,
 * and shows a message with a reload button in place of the page, inside the layout. Going to
 * another page clears it.
 */
class PageErrorBoundary extends Component<BoundaryProps, BoundaryState> {
  override state: BoundaryState = { error: null, resetKey: this.props.resetKey };

  static getDerivedStateFromError(error: unknown): Partial<BoundaryState> {
    return { error: error ?? new Error('Unknown error') };
  }

  static getDerivedStateFromProps(props: BoundaryProps, state: BoundaryState): Partial<BoundaryState> | null {
    return props.resetKey !== state.resetKey ? { error: null, resetKey: props.resetKey } : null;
  }

  override render() {
    if (!this.state.error) return this.props.children;
    const notLoaded = this.state.error instanceof PageLoadError;
    const message = (
      <EmptyState
        title={notLoaded ? 'This page could not be loaded' : 'Something went wrong on this page'}
        action={
          <Button variant="primary" icon={<RotateCw size={16} />} onClick={() => window.location.reload()}>
            Reload
          </Button>
        }
      >
        {notLoaded
          ? 'The portal may have been updated since this tab opened, or the connection was lost. Reload to try again.'
          : 'Reload to try again. If this keeps happening, tell your administrator.'}
      </EmptyState>
    );
    // In place of the whole app there is no layout around the message: it is the page's main content.
    return this.props.wholeApp ? <main className="content">{message}</main> : message;
  }
}

/**
 * Around the whole app (P2-FEC-14): the same message for what the shell throws while it renders
 * (the menu, the bell, the banners, the sign-in page). Those are outside every page's frame, so a
 * failure there used to take the whole app down and leave a blank page with no way back.
 */
export function AppFrame({ children }: { children: ReactNode }) {
  return (
    <PageErrorBoundary resetKey="" wholeApp>
      {children}
    </PageErrorBoundary>
  );
}

/** Where a page goes in a layout: a spinner while its code loads, and a message if it fails. */
export function PageFrame({ children }: { children: ReactNode }) {
  // The query string too: a page can fail on what it reads from there (a chart in the explorer's
  // address), and Back to the address that worked used to keep the message up (P2-FEC-16). While
  // no message is shown a new key changes nothing, so a page that writes its address is not disturbed.
  const { pathname, search } = useLocation();
  return (
    <PageErrorBoundary resetKey={pathname + search}>
      <Suspense fallback={<Spinner label="Loading…" />}>{children}</Suspense>
    </PageErrorBoundary>
  );
}
