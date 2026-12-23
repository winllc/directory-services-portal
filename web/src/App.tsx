import { Fragment } from 'react';
import { Route, Routes, useLocation, useSearchParams } from 'react-router-dom';
import { Layout, UnlicensedLayout } from './components/Layout';
import { RequireAdmin, RequireAuth } from './lib/auth';
import { AUDIT_PATH, LicenseGate, RequireAnyLicense, RequireLicense } from './lib/license';
import type { LicensedFeatureId } from '@dsp/shared';
import { LoginPage } from './pages/LoginPage';
import { HomePage } from './pages/HomePage';
import { DirectoryPage } from './pages/DirectoryPage';
import { CreateEntryPage, EntryPage } from './pages/EntryPage';
import { MyProfilePage } from './pages/MyProfilePage';
import { GroupsPage } from './pages/GroupsPage';
import { SponsoredPage } from './pages/SponsoredPage';
import { GroupPage } from './pages/GroupPage';
import { NewGroupPage } from './pages/NewGroupPage';
import { NotLicensedPage } from './pages/NotLicensedPage';
import { EmptyState } from './components/ui';
import { SiteBanners } from './components/SiteBanners';
import { AppFrame } from './components/PageFrame';
import { lazyPage } from './lib/lazyPage';

// Administration and metrics pages: fetched the first time they are shown (FE-07), so that what
// every user downloads first leaves them out.
const SchemaPage = lazyPage(() => import('./pages/admin/SchemaPage').then((m) => m.SchemaPage));
const FormsPage = lazyPage(() => import('./pages/admin/FormsPage').then((m) => m.FormsPage));
const FormEditorPage = lazyPage(() => import('./pages/admin/FormEditorPage').then((m) => m.FormEditorPage));
const DefinitionsPage = lazyPage(() => import('./pages/admin/DefinitionsPage').then((m) => m.DefinitionsPage));
const DefinitionEditorPage = lazyPage(() => import('./pages/admin/DefinitionEditorPage').then((m) => m.DefinitionEditorPage));
const PermissionsPage = lazyPage(() => import('./pages/admin/PermissionsPage').then((m) => m.PermissionsPage));
const AuditPage = lazyPage(() => import('./pages/admin/AuditPage').then((m) => m.AuditPage));
const LicensePage = lazyPage(() => import('./pages/admin/LicensePage').then((m) => m.LicensePage));
const IntegrationsPage = lazyPage(() => import('./pages/admin/IntegrationsPage').then((m) => m.IntegrationsPage));
const LdapDirectoriesPage = lazyPage(() => import('./pages/admin/LdapDirectoriesPage').then((m) => m.LdapDirectoriesPage));
const AnalysisListPage = lazyPage(() => import('./pages/admin/AnalysisListPage').then((m) => m.AnalysisListPage));
const AnalysisEditorPage = lazyPage(() => import('./pages/admin/AnalysisEditorPage').then((m) => m.AnalysisEditorPage));
const AnalysisResultsPage = lazyPage(() => import('./pages/admin/AnalysisResultsPage').then((m) => m.AnalysisResultsPage));
const MetricsHomePage = lazyPage(() => import('./pages/metrics/MetricsHomePage').then((m) => m.MetricsHomePage));
const OverviewPage = lazyPage(() => import('./pages/metrics/OverviewPage').then((m) => m.OverviewPage));
const DashboardPage = lazyPage(() => import('./pages/metrics/DashboardPage').then((m) => m.DashboardPage));
const DashboardEditorPage = lazyPage(() => import('./pages/metrics/DashboardEditorPage').then((m) => m.DashboardEditorPage));
const ExplorerPage = lazyPage(() => import('./pages/metrics/ExplorerPage').then((m) => m.ExplorerPage));

const admin = (el: React.ReactNode) => <RequireAdmin>{el}</RequireAdmin>;
const licensed = (feature: LicensedFeatureId) => (el: React.ReactNode) => <RequireLicense feature={feature}>{el}</RequireLicense>;
const directories = licensed('directory-editor');
const profile = licensed('self-service-profile');
const metrics = licensed('metrics');
const forms = (el: React.ReactNode) => admin(licensed('form-builder')(el));
const analysis = (el: React.ReactNode) => admin(licensed('data-analysis')(el));
/** Group access is self-service as much as directory editing: either feature (as the API). */
const groups = (el: React.ReactNode) => <RequireAnyLicense features={['directory-editor', 'self-service-profile']}>{el}</RequireAnyLicense>;

/**
 * A page that shows one item (an entry, a group, a dashboard, a directory's overview) starts anew
 * when the address names another one. Going from one to the other by Back, Forward or a link
 * stays on the same route, and what was open on the first went along to the second: a "Delete?"
 * question, a page or a filter of the members, the error of a refresh (P2-FEP-18). `param`: the
 * part of the query string that names the item, for the pages that keep it there.
 */
function PerItem({ param, children }: { param?: string; children: React.ReactNode }) {
  const { pathname } = useLocation();
  const [params] = useSearchParams();
  return <Fragment key={`${pathname}?${param ? (params.get(param) ?? '') : ''}`}>{children}</Fragment>;
}
const perItem = (el: React.ReactNode, param?: string) => <PerItem param={param}>{el}</PerItem>;

/**
 * Signed in, before the license: the full app, or (no license in effect) only the license screen
 * and the audit log (administrators) or the "not licensed" page (everyone else).
 */
const unlicensedPage = (isAdmin: boolean, path: string) => (
  <UnlicensedLayout>{!isAdmin ? <NotLicensedPage /> : path === AUDIT_PATH ? <AuditPage /> : <LicensePage />}</UnlicensedLayout>
);

const shell = (
  <RequireAuth>
    <LicenseGate unlicensed={unlicensedPage}>
      <Layout />
    </LicenseGate>
  </RequireAuth>
);

export function App() {
  return (
    <AppFrame>
      <SiteBanners />
      <Routes>
        <Route path="/login" element={<LoginPage />} />
        <Route element={shell}>
          <Route index element={<HomePage />} />
          <Route path="me" element={profile(<MyProfilePage />)} />
          <Route path="groups" element={groups(<GroupsPage />)} />
          <Route path="sponsored" element={<SponsoredPage />} />
          <Route path="groups/new" element={directories(<NewGroupPage />)} />
          <Route path="groups/:definitionId/group" element={groups(perItem(<GroupPage />, 'dn'))} />
          <Route path="d/:slug" element={directories(<DirectoryPage />)} />
          <Route path="d/:slug/new" element={directories(<CreateEntryPage />)} />
          <Route path="d/:slug/entry" element={directories(perItem(<EntryPage />, 'dn'))} />
          <Route path="metrics" element={metrics(<MetricsHomePage />)} />
          <Route path="metrics/explore" element={metrics(<ExplorerPage />)} />
          <Route path="metrics/directories/:slug" element={metrics(perItem(<OverviewPage />))} />
          <Route path="metrics/dashboards/:id" element={metrics(perItem(<DashboardPage />))} />
          <Route path="metrics/dashboards/:id/edit" element={admin(metrics(<DashboardEditorPage />))} />
          <Route path="admin/schema" element={admin(<SchemaPage />)} />
          <Route path="admin/forms" element={forms(<FormsPage />)} />
          <Route path="admin/forms/:id" element={forms(<FormEditorPage />)} />
          <Route path="admin/definitions" element={forms(<DefinitionsPage />)} />
          <Route path="admin/definitions/:id" element={forms(<DefinitionEditorPage />)} />
          <Route path="admin/permissions" element={admin(<PermissionsPage />)} />
          <Route path="admin/audit" element={admin(<AuditPage />)} />
          <Route path="admin/integrations" element={admin(<IntegrationsPage />)} />
          <Route path="admin/ldap-directories" element={admin(<LdapDirectoriesPage />)} />
          <Route path="admin/license" element={admin(<LicensePage />)} />
          <Route path="unlicensed" element={<NotLicensedPage />} />
          <Route path="admin/analysis" element={analysis(<AnalysisListPage />)} />
          <Route path="admin/analysis/results/:jobId" element={analysis(<AnalysisResultsPage />)} />
          <Route path="admin/analysis/:id" element={analysis(<AnalysisEditorPage />)} />
          <Route path="*" element={<EmptyState title="Page not found">The page you requested does not exist.</EmptyState>} />
        </Route>
      </Routes>
    </AppFrame>
  );
}
