import { useMemo, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { KeyRound, Plus, Search, Trash2, User, UsersRound } from 'lucide-react';
import type { DefinitionName, LdapDirectoryStatus, PermissionGrant, SubjectSearchResult, SubjectType } from '@dsp/shared';
import { rdnValue } from '@dsp/shared';
import { useDefinitionNames, useGrantMutations, useGrants, useLdapDirectories, useSubjects } from '../../api/hooks';
import { DefinitionIcon } from '../../components/Layout';
import { Alert, Badge, Button, Card, ConfirmDialog, EmptyState, ErrorAlert, PageHeader, Spinner, Tabs, cx, useDebounced, useToast } from '../../components/ui';

function SubjectIcon({ type }: { type: SubjectType }) {
  return type === 'user' ? <User size={16} aria-label="User" /> : <UsersRound size={16} aria-label="Group" />;
}

/** The configured LDAP directories when there are several (grants then name the subject's), else empty. */
function useSeveralDirectories(): LdapDirectoryStatus[] {
  return useDirectoryList().list;
}

/**
 * The same, with whether the list is known yet. Until it is, nobody can say which directory a
 * person would be searched in (none given means the primary one, which need not be the
 * definition's), so the search waits for it (P2-FEP-05).
 */
function useDirectoryList(): { list: LdapDirectoryStatus[]; known: boolean; error: unknown } {
  const q = useLdapDirectories();
  const all = q.data?.directories ?? [];
  return { list: all.length > 1 ? all : [], known: q.data !== undefined, error: q.error };
}

/** The id a definition's or grant's directory reference stands for ("default", or none: the first). */
function resolveDirectory(list: LdapDirectoryStatus[], id?: string): string | undefined {
  return (list.find((x) => x.id === id) ?? (!id || id === 'default' ? list[0] : undefined))?.id ?? id;
}

function AddGrant({ definition }: { definition: DefinitionName }) {
  const [type, setType] = useState<SubjectType>('user');
  const [query, setQuery] = useState('');
  const [picked, setPicked] = useState<SubjectSearchResult | null>(null);
  const [access, setAccess] = useState<'read' | 'write'>('read');
  const { list: directories, known: directoriesKnown, error: directoriesError } = useDirectoryList();
  // Users and groups are searched in one directory: the definition's unless another is chosen.
  const [chosenDirectory, setChosenDirectory] = useState<string | undefined>(undefined);
  const subjectDirectory = directories.length ? (chosenDirectory ?? resolveDirectory(directories, definition.directory)) : undefined;
  const debounced = useDebounced(query, 250);
  const subjects = useSubjects(debounced, type, subjectDirectory, directoriesKnown);
  // What is offered was found in the directory and for the kind now chosen (P2-FEP-05): the hook
  // keeps the previous list only while the typed text changes.
  const found = subjects.data;
  const { create } = useGrantMutations();
  const toast = useToast();
  const readonly = definition.mode === 'readonly';

  const submit = () => {
    if (!picked) return;
    create.mutate(
      {
        definitionId: definition.id,
        subjectType: picked.type,
        subject: picked.id,
        subjectLabel: picked.label,
        access: readonly ? 'read' : access,
        ...(subjectDirectory ? { directory: subjectDirectory } : {}),
      },
      {
        onSuccess: () => {
          toast.success(`Granted ${readonly ? 'read' : access} access to ${picked.label}`);
          setPicked(null);
          setQuery('');
        },
      },
    );
  };

  return (
    <div className="add-grant">
      {directories.length > 0 && (
        <select
          className="input select"
          aria-label="Directory of the user or group"
          value={subjectDirectory}
          onChange={(e) => {
            setChosenDirectory(e.target.value);
            setPicked(null);
          }}
        >
          {directories.map((x) => (
            <option key={x.id} value={x.id} disabled={!x.enabled}>
              {x.name}
              {x.enabled ? '' : ' (not licensed)'}
            </option>
          ))}
        </select>
      )}
      <div className="segmented" role="radiogroup" aria-label="Subject type">
        {(['user', 'group'] as const).map((t) => (
          <button
            key={t}
            type="button"
            role="radio"
            aria-checked={type === t}
            className={cx(type === t && 'active')}
            onClick={() => {
              setType(t);
              setPicked(null);
            }}
          >
            <SubjectIcon type={t} /> {t === 'user' ? 'User' : 'Group'}
          </button>
        ))}
      </div>
      {picked ? (
        <div className="picked-subject">
          <SubjectIcon type={picked.type} />
          <div>
            <strong>{picked.label}</strong>
            <div className="muted small">{picked.dn}</div>
          </div>
          <button type="button" className="link-btn" onClick={() => setPicked(null)}>
            Change
          </button>
        </div>
      ) : (
        <div className="subject-search">
          <div className="search-box">
            <Search size={16} aria-hidden />
            <input className="input" placeholder={`Search ${type}s in the directory…`} value={query} onChange={(e) => setQuery(e.target.value)} aria-label={`Search ${type}s`} />
          </div>
          <ul className="subject-results">
            {found?.map((s) => (
              <li key={s.type + s.id}>
                <button type="button" onClick={() => setPicked(s)}>
                  <SubjectIcon type={s.type} />
                  <span>
                    {s.label}
                    <span className="muted small"> {s.dn}</span>
                  </span>
                </button>
              </li>
            ))}
            {found?.length === 0 && <li className="muted empty-inline">No {type}s found.</li>}
          </ul>
          <ErrorAlert error={directoriesError ?? subjects.error} />
        </div>
      )}
      <div className="add-grant-actions">
        <select className="input select" value={readonly ? 'read' : access} disabled={readonly} onChange={(e) => setAccess(e.target.value as 'read' | 'write')} aria-label="Access level">
          <option value="read">Can view</option>
          <option value="write">Can view and edit</option>
        </select>
        <Button variant="primary" icon={<Plus size={16} />} disabled={!picked} loading={create.isPending} onClick={submit}>
          Grant access
        </Button>
      </div>
      <ErrorAlert error={create.error} />
    </div>
  );
}

function GrantsTable({ grants, definition }: { grants: PermissionGrant[]; definition: DefinitionName }) {
  const directories = useSeveralDirectories();
  const directoryName = (g: PermissionGrant) => {
    const id = resolveDirectory(directories, g.directory ?? definition.directory);
    return directories.find((x) => x.id === id)?.name ?? id;
  };
  const { create, remove } = useGrantMutations();
  const toast = useToast();
  const [revoking, setRevoking] = useState<PermissionGrant | null>(null);
  const subjectName = (g: PermissionGrant) => g.subjectLabel ?? (g.subjectType === 'group' ? rdnValue(g.subject) : g.subject);
  if (!grants.length) return <p className="muted">No explicit grants. {definition.everyoneCanRead ? 'Every signed-in user can read.' : 'Only administrators can access this directory.'}</p>;
  return (
    <div className="table-wrap">
      <table className="table table-compact">
        <thead>
          <tr>
            <th>Subject</th>
            <th>Access</th>
            <th aria-label="Actions" />
          </tr>
        </thead>
        <tbody>
          {grants.map((g) => (
            <tr key={g.id}>
              <td>
                <div className="cell-with-icon">
                  <SubjectIcon type={g.subjectType} />
                  <div>
                    <strong>{subjectName(g)}</strong>
                    <div className="muted small">{g.subject}</div>
                    {directories.length > 0 && <div className="muted small">Directory: {directoryName(g)}</div>}
                  </div>
                </div>
              </td>
              <td>
                <select
                  className="input select select-sm"
                  value={g.access}
                  disabled={definition.mode === 'readonly'}
                  aria-label={`Access for ${g.subjectLabel ?? g.subject}`}
                  onChange={(e) =>
                    create.mutate(
                      {
                        definitionId: g.definitionId,
                        subjectType: g.subjectType,
                        subject: g.subject,
                        subjectLabel: g.subjectLabel,
                        access: e.target.value as 'read' | 'write',
                        ...(g.directory ? { directory: g.directory } : {}),
                      },
                      { onSuccess: () => toast.success('Access updated'), onError: (err) => toast.error(err) },
                    )
                  }
                >
                  <option value="read">Can view</option>
                  <option value="write">Can view and edit</option>
                </select>
              </td>
              <td className="cell-actions">
                <Button
                  size="sm"
                  variant="ghost"
                  icon={<Trash2 size={14} />}
                  onClick={() => setRevoking(g)}
                >
                  Revoke
                </Button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <ConfirmDialog
        open={!!revoking}
        title="Revoke access"
        message={
          revoking && (
            <>
              Revoke the access of <strong>{subjectName(revoking)}</strong> ({revoking.subjectType}) to <strong>{definition.name}</strong>
              {directories.length > 0 && <> in directory {directoryName(revoking)}</>}? It takes effect at once.
            </>
          )
        }
        confirmLabel="Revoke"
        loading={remove.isPending}
        onCancel={() => setRevoking(null)}
        onConfirm={() =>
          revoking &&
          remove.mutate(revoking.id, {
            onSuccess: () => {
              setRevoking(null);
              toast.success('Access revoked');
            },
            onError: (err) => {
              setRevoking(null);
              toast.error(err);
            },
          })
        }
      />
    </div>
  );
}

/**
 * Who may do what, in every directory definition. A row is one user or group of one LDAP directory:
 * the same login in two directories is two people (P2-FEP-10; they shared a row, and each cell
 * showed whichever of their grants came first).
 */
function Matrix({ definitions, grants }: { definitions: DefinitionName[]; grants: PermissionGrant[] }) {
  const directories = useSeveralDirectories();
  // Rows and cells are worked out once per list of grants: looking the grant of every cell up in
  // the list took seconds with a few thousand grants, again after every grant or revoke.
  const { subjects, cells } = useMemo(() => {
    const definitionDirectory = new Map(definitions.map((d) => [d.id, d.directory]));
    const rows = new Map<string, { type: SubjectType; label: string; directory?: string }>();
    const cells = new Map<string, PermissionGrant>();
    for (const g of grants) {
      // With one directory (the list is empty then) everybody is in it.
      const directory = directories.length ? resolveDirectory(directories, g.directory ?? definitionDirectory.get(g.definitionId)) : undefined;
      const key = `${directory ?? ''}|${g.subjectType}:${g.subject.toLowerCase()}`;
      if (!rows.has(key)) rows.set(key, { type: g.subjectType, label: g.subjectLabel ?? g.subject, directory: directory && (directories.find((x) => x.id === directory)?.name ?? directory) });
      if (!cells.has(`${g.definitionId}|${key}`)) cells.set(`${g.definitionId}|${key}`, g);
    }
    return { subjects: [...rows.entries()].sort((a, b) => a[1].label.localeCompare(b[1].label)), cells };
  }, [grants, definitions, directories]);
  return (
    <div className="table-wrap">
      <table className="table table-compact matrix">
        <thead>
          <tr>
            <th>Subject</th>
            {definitions.map((d) => (
              <th key={d.id}>{d.name}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          <tr>
            <td>
              <em>All signed-in users</em>
            </td>
            {definitions.map((d) => (
              <td key={d.id}>{d.everyoneCanRead ? <Badge>view</Badge> : <span className="muted">—</span>}</td>
            ))}
          </tr>
          {subjects.map(([key, s]) => (
            <tr key={key}>
              <td>
                <div className="cell-with-icon">
                  <SubjectIcon type={s.type} /> {s.label}
                  {s.directory && <span className="muted small">Directory: {s.directory}</span>}
                </div>
              </td>
              {definitions.map((d) => {
                const g = cells.get(`${d.id}|${key}`);
                return <td key={d.id}>{g ? g.access === 'write' ? <Badge tone="success">edit</Badge> : <Badge tone="info">view</Badge> : <span className="muted">—</span>}</td>;
              })}
            </tr>
          ))}
        </tbody>
      </table>
      <p className="muted small">Administrators always have full access to read/write directories. White pages are never writable.</p>
    </div>
  );
}

export function PermissionsPage() {
  const defs = useDefinitionNames();
  const grants = useGrants();
  const [params, setParams] = useSearchParams();
  const [tab, setTab] = useState<'definition' | 'matrix'>('definition');
  // The definition in the address, or the first: also when the address names one that is gone
  // (deleted since the link was made), which left the right half of the page empty (P2-FEP-18).
  const selected = defs.data?.find((d) => d.id === params.get('definition')) ?? defs.data?.[0];

  if (defs.isLoading || grants.isLoading) return <Spinner />;

  return (
    <div className="page page-wide">
      <PageHeader icon={<KeyRound size={22} />} title="Permissions" subtitle="Grant users or directory groups read or write access to specific directory definitions." />
      <ErrorAlert error={defs.error ?? grants.error} />
      {!defs.data ? null : !defs.data.length ? (
        // Only when the list was read and is empty: a list that could not be read is the error above.
        <EmptyState title="No directory definitions" icon={<KeyRound size={28} />}>Create a directory definition first.</EmptyState>
      ) : (
        <>
          <Tabs
            value={tab}
            onChange={setTab}
            tabs={[
              { id: 'definition', label: 'By directory' },
              { id: 'matrix', label: 'Overview matrix' },
            ]}
          />
          {tab === 'matrix' ? (
            <Card>
              <Matrix definitions={defs.data} grants={grants.data ?? []} />
            </Card>
          ) : (
            <div className="split split-narrow">
              <nav className="card definition-picker" aria-label="Directory definitions">
                {defs.data.map((d) => {
                  const count = grants.data?.filter((g) => g.definitionId === d.id).length ?? 0;
                  return (
                    <button key={d.id} type="button" className={cx('picker-item', d.id === selected?.id && 'active')} onClick={() => setParams({ definition: d.id })}>
                      <DefinitionIcon icon={d.icon} />
                      <span className="picker-name">{d.name}</span>
                      <span className="muted small">{count}</span>
                    </button>
                  );
                })}
              </nav>
              {selected && (
                <div className="stack">
                  <Card
                    title={selected.name}
                    subtitle={<code>{selected.baseDn}</code>}
                    actions={
                      <>
                        {selected.mode === 'readonly' ? <Badge tone="info">White pages</Badge> : <Badge tone="success">Read / write</Badge>}
                        {selected.everyoneCanRead && <Badge>Everyone can view</Badge>}
                      </>
                    }
                  >
                    {selected.mode === 'readonly' && <Alert tone="info">This is a read-only definition: grants can only give view access.</Alert>}
                    <GrantsTable definition={selected} grants={grants.data?.filter((g) => g.definitionId === selected.id) ?? []} />
                  </Card>
                  <Card title="Add access">
                    <AddGrant key={selected.id} definition={selected} />
                  </Card>
                </div>
              )}
            </div>
          )}
        </>
      )}
    </div>
  );
}
