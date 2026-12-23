import { useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import type { SponsoredEntry } from '@dsp/shared';
import { api } from '../api/client';
import { NavLink, Outlet, useLocation } from 'react-router-dom';
import {
  BadgeCheck,
  BarChart3,
  BookOpen,
  Briefcase,
  Building2,
  Contact,
  Database,
  Folder,
  FormInput,
  Globe,
  History,
  Home,
  KeyRound,
  Laptop,
  LayoutList,
  LogOut,
  Menu,
  Phone,
  Server,
  Shield,
  ShieldCheck,
  UserCircle2,
  Users,
  UsersRound,
  Workflow,
  X,
  CalendarClock,
} from 'lucide-react';
import { useDefinitions, useGroupDirectories, useGroupRequestSummary, useLicense, useServerInfo } from '../api/hooks';
import { useAuth, useUser } from '../lib/auth';
import { AUDIT_PATH, featureEnabled, LICENSE_PATH, licenseMenuVisible, LicenseNotices, licenseSummary } from '../lib/license';
import { Alert, Badge, Button, cx, Modal } from './ui';
import { JobsMenu } from './jobs/JobsMenu';
import { PageFrame } from './PageFrame';

export const DEFINITION_ICONS: Record<string, typeof Users> = {
  users: Users,
  book: BookOpen,
  laptop: Laptop,
  group: UsersRound,
  briefcase: Briefcase,
  building: Building2,
  folder: Folder,
  shield: Shield,
  server: Server,
  globe: Globe,
  phone: Phone,
  contact: Contact,
};

export function DefinitionIcon({ icon, size = 18 }: { icon?: string; size?: number }) {
  const Icon = (icon && DEFINITION_ICONS[icon]) || Folder;
  return <Icon size={size} aria-hidden />;
}

function NavItem({ to, icon, children, end, count, countLabel }: { to: string; icon: ReactNode; children: ReactNode; end?: boolean; count?: number; countLabel?: string }) {
  return (
    <NavLink to={to} end={end} className={({ isActive }) => cx('nav-item', isActive && 'active')}>
      {icon}
      <span className="nav-text">{children}</span>
      {!!count && (
        <>
          <span className="nav-count" aria-hidden="true">
            {count}
          </span>
          {countLabel && <span className="sr-only">, {countLabel}</span>}
        </>
      )}
    </NavLink>
  );
}

/**
 * A sign-out the server never heard of (P2-FEC-06): the session is still open, so the user stays
 * signed in and is told, instead of being shown the login page over a session that still works.
 * Not dismissed by Escape or a click outside: it is answered with one of its buttons.
 */
function SignOutFailed() {
  const { signOutError, logout, dismissSignOutError } = useAuth();
  const [retrying, setRetrying] = useState(false);
  const retry = async () => {
    setRetrying(true);
    try {
      await logout();
    } finally {
      setRetrying(false);
    }
  };
  return (
    <Modal
      open={signOutError !== null}
      onClose={dismissSignOutError}
      title="You are still signed in"
      dismissible={false}
      footer={
        <>
          <Button onClick={dismissSignOutError}>Stay signed in</Button>
          <Button variant="primary" onClick={retry} loading={retrying}>
            Try again
          </Button>
        </>
      }
    >
      <Alert tone="danger" title="Could not sign out">
        {signOutError}
      </Alert>
      <p>Your session is still open on this computer. Try again in a moment. If it keeps failing, close the browser to end the session.</p>
    </Modal>
  );
}

export function Layout() {
  const user = useUser();
  const { logout } = useAuth();
  const license = useLicense();
  const has = (feature: Parameters<typeof featureEnabled>[1]) => featureEnabled(license.data, feature);
  const defs = useDefinitions(has('directory-editor'));
  // Group access is offered when a group directory takes requests (either feature, as the API).
  const groupFeature = has('directory-editor') || has('self-service-profile');
  const groupDirs = useGroupDirectories(groupFeature);
  const showGroups = groupFeature && (groupDirs.data?.length ?? 0) > 0;
  const groupSummary = useGroupRequestSummary(showGroups);
  const toReview = groupSummary.data?.toReview ?? 0;
  // Entries that end and name this user as sponsor: shown only when there are some.
  const sponsored = useQuery({
    queryKey: ['sponsored'],
    queryFn: () => api.get<SponsoredEntry[]>('/api/sponsored', { background: true }),
    staleTime: 5 * 60_000,
    enabled: has('directory-editor') || has('self-service-profile'),
  });
  const ending = (sponsored.data ?? []).filter((e) => e.daysLeft <= 14).length;
  const info = useServerInfo();
  const [open, setOpen] = useState(false);
  const location = useLocation();
  const [lastPath, setLastPath] = useState(location.pathname);
  if (lastPath !== location.pathname) {
    setLastPath(location.pathname);
    setOpen(false);
  }

  const initials = user.displayName
    .split(/\s+/)
    .map((p) => p[0])
    .slice(0, 2)
    .join('')
    .toUpperCase();

  return (
    <div className={cx('app-shell', open && 'nav-open')}>
      <a className="skip-link" href="#main">
        Skip to main content
      </a>
      <aside className="sidebar" aria-label="Main navigation">
        <div className="brand">
          <div className="brand-logo">
            <Database size={18} />
          </div>
          <div>
            <div className="brand-name">Directory Portal</div>
            <div className="brand-sub">{info.data?.baseDn ?? '…'}</div>
          </div>
          <button className="icon-btn nav-close" onClick={() => setOpen(false)} aria-label="Close menu">
            <X size={18} />
          </button>
        </div>

        <nav className="nav">
          <NavItem to="/" end icon={<Home size={18} />}>
            Home
          </NavItem>
          {has('self-service-profile') && (
            <NavItem to="/me" icon={<UserCircle2 size={18} />}>
              My profile
            </NavItem>
          )}
          {showGroups && (
            <NavItem
              to={toReview > 0 ? '/groups?tab=review' : '/groups'}
              icon={<UsersRound size={18} />}
              count={toReview}
              countLabel={`${toReview} ${toReview === 1 ? 'request' : 'requests'} to review`}
            >
              Group access
            </NavItem>
          )}
          {(sponsored.data?.length ?? 0) > 0 && (
            <NavItem to="/sponsored" icon={<CalendarClock size={18} />} count={ending} countLabel={`${ending} ending soon`}>
              Sponsored entries
            </NavItem>
          )}
          {has('metrics') && (
            <NavItem to="/metrics" icon={<BarChart3 size={18} />}>
              Metrics
            </NavItem>
          )}

          {has('directory-editor') && (
            <>
              <div className="nav-heading">Directories</div>
              {defs.data?.map((d) => (
                <NavItem key={d.id} to={`/d/${d.slug}`} icon={<DefinitionIcon icon={d.icon} />}>
                  {d.name}
                  {d.mode === 'readonly' && <span className="nav-pill">RO</span>}
                </NavItem>
              ))}
              {defs.data?.length === 0 && <div className="nav-empty">No directories available</div>}
            </>
          )}

          {user.isAdmin && (
            <>
              <div className="nav-heading">Administration</div>
              {has('form-builder') && (
                <>
                  <NavItem to="/admin/definitions" icon={<LayoutList size={18} />}>
                    Directory definitions
                  </NavItem>
                  <NavItem to="/admin/forms" icon={<FormInput size={18} />}>
                    Forms
                  </NavItem>
                </>
              )}
              <NavItem to="/admin/schema" icon={<Database size={18} />}>
                Schema
              </NavItem>
              <NavItem to="/admin/permissions" icon={<KeyRound size={18} />}>
                Permissions
              </NavItem>
              {has('data-analysis') && (
                <NavItem to="/admin/analysis" icon={<ShieldCheck size={18} />}>
                  Data analysis
                </NavItem>
              )}
              <NavItem to="/admin/audit" icon={<History size={18} />}>
                Audit log
              </NavItem>
              <NavItem to="/admin/integrations" icon={<Workflow size={18} />}>
                Integrations
              </NavItem>
              <NavItem to="/admin/ldap-directories" icon={<Server size={18} />}>
                LDAP directories
              </NavItem>
              {licenseMenuVisible(license.data) && (
                <NavItem to={LICENSE_PATH} icon={<BadgeCheck size={18} />}>
                  License
                </NavItem>
              )}
            </>
          )}
        </nav>

        <div className="sidebar-footer">
          {info.data && (
            <div className="conn-status" title={info.data.error ?? info.data.ldapUrl ?? 'In-memory demo directory'}>
              <span className={cx('dot', info.data.connected ? 'dot-ok' : 'dot-bad')} />
              {info.data.mode === 'memory' ? 'Demo directory' : info.data.connected ? 'Connected' : 'Directory unreachable'}
            </div>
          )}
          {user.isAdmin && license.data && (
            <div className="license-status" title={license.data.message}>
              {licenseSummary(license.data)}
            </div>
          )}
        </div>
      </aside>
      <div className="nav-scrim" onClick={() => setOpen(false)} />

      <div className="main">
        <header className="topbar">
          <button className="icon-btn nav-toggle" onClick={() => setOpen(true)} aria-label="Open menu">
            <Menu size={20} />
          </button>
          <div className="topbar-spacer" />
          <JobsMenu />
          <div className="user-menu">
            <div className="avatar" aria-hidden>
              {initials}
            </div>
            <div className="user-meta">
              <div className="user-name">
                {user.displayName} {user.isAdmin && <Badge tone="accent">Admin</Badge>}
              </div>
              <div className="user-dn" title={user.dn}>
                {user.username}
              </div>
            </div>
            <button className="icon-btn" onClick={() => logout()} aria-label="Sign out" title="Sign out">
              <LogOut size={18} />
            </button>
          </div>
        </header>
        <LicenseNotices />
        <SignOutFailed />
        <main className="content" id="main" tabIndex={-1}>
          <PageFrame>
            <Outlet />
          </PageFrame>
        </main>
      </div>
    </div>
  );
}

/**
 * The shell while no license is in effect: no navigation (nothing else works), just who is signed
 * in and sign-out, around the license screen or the "not licensed" page.
 */
export function UnlicensedLayout({ children }: { children: ReactNode }) {
  const user = useUser();
  const { logout } = useAuth();
  return (
    <div className="bare-shell">
      <header className="topbar">
        <div className="brand">
          <div className="brand-logo">
            <Database size={18} />
          </div>
          <div className="brand-name">Directory Portal</div>
        </div>
        {user.isAdmin && (
          <nav className="bare-nav" aria-label="Administration">
            <NavLink to={LICENSE_PATH} className={({ isActive }) => cx('bare-nav-link', isActive && 'active')}>
              <KeyRound size={16} /> License
            </NavLink>
            <NavLink to={AUDIT_PATH} className={({ isActive }) => cx('bare-nav-link', isActive && 'active')}>
              <History size={16} /> Audit log
            </NavLink>
          </nav>
        )}
        <div className="topbar-spacer" />
        <div className="user-menu">
          <div className="user-meta">
            <div className="user-name">
              {user.displayName} {user.isAdmin && <Badge tone="accent">Admin</Badge>}
            </div>
            <div className="user-dn" title={user.dn}>
              {user.username}
            </div>
          </div>
          <Button icon={<LogOut size={16} />} onClick={() => logout()}>
            Sign out
          </Button>
        </div>
      </header>
      <SignOutFailed />
      <main className="content" id="main">
        <PageFrame>{children}</PageFrame>
      </main>
    </div>
  );
}
