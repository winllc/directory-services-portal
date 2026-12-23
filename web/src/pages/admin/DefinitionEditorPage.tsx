import { useMemo, useState, useRef } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { ArrowLeft, BookOpen, FolderTree, Pencil, Play } from 'lucide-react';
import type { DirectoryDefinition, DirectoryEntry, EntryExpiry, GroupAccess, SelfMatch } from '@dsp/shared';
import { escapeFilterValue, firstAttr, isDnUnder, isValidDn, rdnValue, SchemaIndex, slugify } from '@dsp/shared';
import {
  previewSearch,
  useAdminDefinitions,
  useAdminSchema,
  useDefinitionMutations,
  useForms,
  useLdapDirectories,
  useServerInfo,
  type DefinitionInput,
} from '../../api/hooks';
import { DnBrowser } from '../../components/DnBrowser';
import { DEFINITION_ICONS } from '../../components/Layout';
import { TagSelect } from '../../components/TagSelect';
import { Alert, Button, Card, ErrorAlert, FormRow, PageHeader, Spinner, Toggle, cx, useToast } from '../../components/ui';
import { UnsavedGuard, useUnsaved } from '../../components/UnsavedGuard';

/** A number-of-days setting as typed: a whole number from 1 to `max`, or none. */
const wholeDays = (text: string, max: number) => {
  const n = Math.floor(Number(text));
  return text.trim() && Number.isFinite(n) && n >= 1 ? Math.min(n, max) : undefined;
};

function blank(formId: string, baseDn: string): DefinitionInput {
  return {
    name: '',
    slug: '',
    description: '',
    formId,
    baseDn,
    scope: 'one',
    filter: '',
    mode: 'readwrite',
    everyoneCanRead: false,
    listAttributes: [],
    searchAttributes: [],
    titleAttribute: 'cn',
    createContainers: [baseDn],
    selfMatch: { type: 'none' },
    icon: 'folder',
  };
}

export function DefinitionEditorPage() {
  const { id } = useParams();
  const isNew = !id || id === 'new';
  const defs = useAdminDefinitions();
  const forms = useForms();
  const schema = useAdminSchema();
  if (defs.isLoading || forms.isLoading || schema.isLoading) return <Spinner />;
  const existing = defs.data?.find((d) => d.id === id);
  // "Not found" only when the list was read and does not have it (P2-FEP-09): a list that could not be read says why.
  if (!isNew && !existing) return <div className="page"><ErrorAlert error={(!defs.data && defs.error) || new Error('Definition not found')} /></div>;
  return <DefinitionEditor key={id ?? 'new'} existing={existing} index={schema.data ? new SchemaIndex(schema.data.merged) : undefined} />;
}

function DefinitionEditor({ existing, index }: { existing?: DirectoryDefinition; index?: SchemaIndex }) {
  const forms = useForms();
  const info = useServerInfo();
  const ldapDirectories = useLdapDirectories();
  const navigate = useNavigate();
  const toast = useToast();
  const { create, update } = useDefinitionMutations();
  const [slugTouched, setSlugTouched] = useState(!!existing);
  const [browsing, setBrowsing] = useState<null | 'base' | 'container'>(null);
  const [preview, setPreview] = useState<{ entries: DirectoryEntry[]; truncated: boolean } | null>(null);
  const [previewError, setPreviewError] = useState<unknown>(null);
  const [previewing, setPreviewing] = useState(false);
  const [d, setD] = useState<DefinitionInput>(() => {
    if (existing) {
      const { id: _i, createdAt: _c, updatedAt: _u, ...rest } = existing;
      return { ...structuredClone(rest), filter: rest.filter ?? '', description: rest.description ?? '' };
    }
    const f = forms.data?.[0];
    const def = blank(f?.id ?? '', info.data?.baseDn ?? '');
    if (f) {
      def.titleAttribute = f.rdnAttribute;
      def.listAttributes = f.fields.slice(0, 4).map((x) => x.attribute);
      def.searchAttributes = f.fields.filter((x) => x.widget !== 'textarea').slice(0, 3).map((x) => x.attribute);
    }
    return def;
  });

  // "Every signed-in user can read" as it was before the read-only card switched it on. Looking at
  // that card and going back left a read/write directory open to every signed-in user (P2-FEP-15).
  const readBefore = useRef<boolean | null>(null);

  const form = forms.data?.find((f) => f.id === d.formId);
  // Several LDAP directories: the definition names one ("default" stands for the first). One: nothing to choose.
  const directoryList = ldapDirectories.data?.directories ?? [];
  // The definition names a directory that is not configured (any more). It was shown, and saved,
  // as the first directory: the next Save moved the definition to another LDAP server without a
  // word; with a single directory there was no select, so nothing to put it right with (P2-FEP-15).
  // It is now shown as what it is, and a directory has to be chosen.
  const unknownDirectory = ldapDirectories.data && d.directory && d.directory !== 'default' && !directoryList.some((x) => x.id === d.directory) ? d.directory : undefined;
  const chooseDirectory = directoryList.length > 1 || !!unknownDirectory;
  const ldapDirectory = unknownDirectory ? undefined : (directoryList.find((x) => x.id === d.directory) ?? directoryList[0]);
  const formAttrs = form?.fields.map((f) => f.attribute) ?? [];
  const allAttrs = useMemo(() => index?.schema.attributeTypes.map((a) => a.names[0]).sort((a, b) => a.localeCompare(b)) ?? [], [index]);
  const set = <K extends keyof DefinitionInput>(k: K, v: DefinitionInput[K]) => setD((s) => ({ ...s, [k]: v }));

  const defaultFilter = useMemo(() => {
    if (!form) return '(objectClass=*)';
    const classes = form.objectClasses.filter((c) => c.toLowerCase() !== 'top' && index?.objectClass(c)?.kind !== 'AUXILIARY');
    if (!classes.length) return '(objectClass=*)';
    const parts = classes.map((c) => `(objectClass=${escapeFilterValue(c)})`);
    return parts.length === 1 ? parts[0] : `(&${parts.join('')})`;
  }, [form, index]);

  const problems: string[] = [];
  if (!d.name.trim()) problems.push('Name is required');
  if (!d.slug) problems.push('Slug is required');
  if (!form) problems.push('Choose a form');
  if (!isValidDn(d.baseDn)) problems.push('Base DN is not a valid DN');
  if (unknownDirectory) problems.push(`Choose an LDAP directory: "${unknownDirectory}" is not configured`);
  if (!d.listAttributes.length) problems.push('Choose at least one list column');
  for (const c of d.createContainers) {
    if (!isValidDn(c) || !isDnUnder(c, d.baseDn)) problems.push(`Container ${c} must be within the base DN`);
  }
  if (d.selfMatch.type === 'attribute' && (!d.selfMatch.entryAttribute || !d.selfMatch.userAttribute)) problems.push('Self match needs both attributes');
  // Group access: the form's multi-valued member (or DN) fields can hold members.
  const memberFields = form?.fields.filter((f) => f.multiValued && (['member', 'uniquemember', 'memberuid'].includes(f.attribute.toLowerCase()) || f.format === 'dn')) ?? [];
  const groups: GroupAccess = d.groups ?? { enabled: false, requireReason: false, allowLeave: true };
  const setGroups = (patch: Partial<GroupAccess>) => set('groups', { ...groups, ...patch });
  if (groups.enabled && d.mode === 'readonly') problems.push('Group access needs a read/write directory');
  if (groups.enabled && form && !memberFields.length) problems.push('Group access needs a multi-valued member field in the form');
  // Entry expiry: a date field (the end) and a DN field (the sponsor).
  const dateFields = form?.fields.filter((f) => f.format === 'date') ?? [];
  const sponsorFields =
    form?.fields.filter((f) => f.format === 'dn' || (f.dropdown?.type === 'ldap' && f.dropdown.valueAttribute?.toLowerCase() === 'dn')) ?? [];
  const expiry: EntryExpiry = d.expiry ?? {};
  const setExpiry = (patch: Partial<EntryExpiry>) => set('expiry', { ...expiry, ...patch });
  const expiryOn = !!(expiry.dateAttribute || expiry.sponsorAttribute);
  if (expiryOn && (!expiry.dateAttribute || !expiry.sponsorAttribute)) problems.push('Entry expiry needs both the end date and the sponsor field');

  const runPreview = async () => {
    setPreviewing(true);
    setPreviewError(null);
    try {
      setPreview(
        await previewSearch({
          baseDn: d.baseDn,
          scope: d.scope,
          filter: d.filter?.trim() || defaultFilter,
          attributes: [d.titleAttribute, ...d.listAttributes],
          directory: ldapDirectory?.id,
        }),
      );
    } catch (e) {
      setPreviewError(e);
      setPreview(null);
    } finally {
      setPreviewing(false);
    }
  };

  const unsaved = useUnsaved(d);
  const save = () => {
    const sent = d;
    const payload: DefinitionInput = {
      ...d,
      groups: d.groups
        ? {
            ...d.groups,
            memberAttribute: d.groups.memberAttribute || undefined,
            ownerAttribute: d.groups.ownerAttribute?.trim() || undefined,
            containerOwnerAttribute: d.groups.containerOwnerAttribute?.trim() || undefined,
            requestFilter: d.groups.requestFilter?.trim() || undefined,
            openFilter: d.groups.openFilter?.trim() || undefined,
          }
        : undefined,
      filter: d.filter?.trim() || undefined,
      description: d.description || undefined,
      directory: chooseDirectory ? ldapDirectory?.id : d.directory,
    };
    const onSuccess = (r: DirectoryDefinition) => {
      unsaved.saved(sent);
      toast.success(`“${r.name}” saved`);
      if (!existing) navigate(`/admin/definitions/${r.id}`, { replace: true });
    };
    if (existing) update.mutate({ id: existing.id, def: payload }, { onSuccess });
    else create.mutate(payload, { onSuccess });
  };

  const setSelfMatch = (m: SelfMatch) => set('selfMatch', m);

  return (
    <div className="page">
      <UnsavedGuard dirty={unsaved.dirty} />
      <Link to="/admin/definitions" className="back-link">
        <ArrowLeft size={16} /> Directory definitions
      </Link>
      <PageHeader
        title={existing ? `Edit: ${existing.name}` : 'New directory definition'}
        actions={
          <>
            {existing && (
              <Link className="btn btn-secondary" to={`/d/${existing.slug}`}>
                Open directory
              </Link>
            )}
            <Button variant="primary" onClick={save} loading={create.isPending || update.isPending} disabled={problems.length > 0}>
              Save
            </Button>
          </>
        }
      />
      <ErrorAlert error={create.error ?? update.error} />
      {problems.length > 0 && (d.name || existing) && (
        <Alert tone="warning">
          <ul className="alert-list">{problems.map((p) => <li key={p}>{p}</li>)}</ul>
        </Alert>
      )}

      <Card title="General">
        <div className="form-grid">
          <FormRow label="Name" htmlFor="def-name" required>
            <input
              id="def-name"
              className="input"
              value={d.name}
              onChange={(e) => {
                const name = e.target.value;
                setD((s) => ({ ...s, name, slug: slugTouched ? s.slug : slugify(name) }));
              }}
            />
          </FormRow>
          <FormRow label="URL slug" htmlFor="def-slug" hint={`/d/${d.slug || '…'}`} required>
            <input
              id="def-slug"
              className="input mono"
              value={d.slug}
              onChange={(e) => {
                setSlugTouched(true);
                set('slug', slugify(e.target.value));
              }}
            />
          </FormRow>
          <div className="span-2">
            <FormRow label="Description" htmlFor="def-desc">
              <input id="def-desc" className="input" value={d.description ?? ''} onChange={(e) => set('description', e.target.value)} />
            </FormRow>
          </div>
          <FormRow label="Form (object type)" htmlFor="def-form" hint={form ? `Object classes: ${form.objectClasses.join(', ')}` : undefined}>
            <select
              id="def-form"
              className="input select"
              value={d.formId}
              onChange={(e) => {
                const f = forms.data?.find((x) => x.id === e.target.value);
                setD((s) => ({
                  ...s,
                  formId: e.target.value,
                  titleAttribute: f?.rdnAttribute ?? s.titleAttribute,
                  listAttributes: s.listAttributes.length ? s.listAttributes : (f?.fields.slice(0, 4).map((x) => x.attribute) ?? []),
                }));
              }}
            >
              {!form && <option value="">Choose a form…</option>}
              {forms.data?.map((f) => (
                <option key={f.id} value={f.id}>
                  {f.name}
                </option>
              ))}
            </select>
          </FormRow>
          <div>
            <div className="form-label">Icon</div>
            <div className="icon-picker" role="radiogroup" aria-label="Icon">
              {Object.entries(DEFINITION_ICONS).map(([key, Icon]) => (
                <button key={key} type="button" role="radio" aria-checked={d.icon === key} aria-label={key} className={cx('icon-choice', d.icon === key && 'active')} onClick={() => set('icon', key)}>
                  <Icon size={18} />
                </button>
              ))}
            </div>
          </div>
        </div>
      </Card>

      <Card title="Namespace" subtitle="All reads and writes through this definition are confined to entries below the base DN that match the filter.">
        <div className="form-grid">
          {chooseDirectory && (
            <div className="span-2">
              <FormRow
                label="LDAP directory"
                htmlFor="def-directory"
                hint={ldapDirectory ? `Servers: ${ldapDirectory.servers.join(', ')} · base DN ${ldapDirectory.baseDn}` : undefined}
              >
                <select
                  id="def-directory"
                  className="input select"
                  value={unknownDirectory ?? ldapDirectory?.id ?? ''}
                  onChange={(e) => {
                    const next = directoryList.find((x) => x.id === e.target.value);
                    setD((s) => {
                      // A base DN still at the old directory's default follows the change.
                      const prev = directoryList.find((x) => x.id === s.directory) ?? directoryList[0];
                      const atDefault = !s.baseDn || (prev && s.baseDn.toLowerCase() === prev.baseDn.toLowerCase());
                      const baseDn = atDefault && next ? next.baseDn : s.baseDn;
                      return { ...s, directory: e.target.value, baseDn, createContainers: atDefault ? [baseDn] : s.createContainers };
                    });
                  }}
                >
                  {unknownDirectory && <option value={unknownDirectory}>(not configured: {unknownDirectory})</option>}
                  {directoryList.map((x) => (
                    <option key={x.id} value={x.id} disabled={!x.enabled && x.id !== ldapDirectory?.id}>
                      {x.name}
                      {x.enabled ? '' : ' (not licensed)'}
                    </option>
                  ))}
                </select>
              </FormRow>
            </div>
          )}
          <div className="span-2">
            <FormRow label="Base DN" htmlFor="def-base" required>
              <div className="input-group">
                <input
                  id="def-base"
                  className="input mono"
                  value={d.baseDn}
                  placeholder="ou=people,dc=example,dc=com"
                  onChange={(e) => {
                    const v = e.target.value;
                    setD((s) => ({ ...s, baseDn: v, createContainers: s.createContainers.length <= 1 && (s.createContainers[0] ?? '') === s.baseDn ? [v] : s.createContainers }));
                  }}
                />
                <Button icon={<FolderTree size={16} />} onClick={() => setBrowsing('base')}>
                  Browse
                </Button>
              </div>
            </FormRow>
          </div>
          <FormRow label="Scope" htmlFor="def-scope">
            <select id="def-scope" className="input select" value={d.scope} onChange={(e) => set('scope', e.target.value as 'one' | 'sub')}>
              <option value="one">One level (direct children)</option>
              <option value="sub">Subtree (all descendants)</option>
            </select>
          </FormRow>
          <FormRow label="Filter" htmlFor="def-filter" hint={`Leave empty to use ${defaultFilter}`}>
            <input id="def-filter" className="input mono" value={d.filter ?? ''} placeholder={defaultFilter} onChange={(e) => set('filter', e.target.value)} />
          </FormRow>
          <div className="span-2">
            <FormRow label="Containers for new entries" htmlFor="def-containers" hint="Parent DNs users can create entries in (must be within the base DN).">
              <div className="input-group">
                <TagSelect id="def-containers" options={[d.baseDn].filter(Boolean)} values={d.createContainers} onChange={(v) => set('createContainers', v)} />
                <Button icon={<FolderTree size={16} />} onClick={() => setBrowsing('container')}>
                  Browse
                </Button>
              </div>
            </FormRow>
          </div>
        </div>
        <div className="preview-row">
          <Button icon={<Play size={14} />} size="sm" onClick={runPreview} loading={previewing} disabled={!isValidDn(d.baseDn) || !!unknownDirectory}>
            Test namespace
          </Button>
          {preview && (
            <span className="muted small">
              {preview.entries.length}
              {preview.truncated ? '+' : ''} entries match (showing up to 25)
            </span>
          )}
        </div>
        <ErrorAlert error={previewError} />
        {preview && preview.entries.length > 0 && (
          <ul className="preview-list">
            {preview.entries.map((e) => (
              <li key={e.dn}>
                <strong>{firstAttr(e.attributes, d.titleAttribute) ?? rdnValue(e.dn)}</strong> <code className="muted small">{e.dn}</code>
              </li>
            ))}
          </ul>
        )}
      </Card>

      <Card title="Access mode">
        <div className="mode-choice">
          <button
            type="button"
            className={cx('mode-card', d.mode === 'readwrite' && 'active')}
            onClick={() => {
              // Back from the read-only card: what it switched on is put back as it was.
              const before = readBefore.current;
              readBefore.current = null;
              setD((s) => ({ ...s, mode: 'readwrite', everyoneCanRead: s.mode === 'readonly' && before !== null ? before : s.everyoneCanRead }));
            }}
            aria-pressed={d.mode === 'readwrite'}
          >
            <Pencil size={20} />
            <strong>Read / write directory</strong>
            <span className="muted small">Users with write permission can create, edit and delete entries.</span>
          </button>
          <button
            type="button"
            className={cx('mode-card', d.mode === 'readonly' && 'active')}
            onClick={() => {
              if (d.mode !== 'readonly') readBefore.current = d.everyoneCanRead;
              setD((s) => ({ ...s, mode: 'readonly', everyoneCanRead: true }));
            }}
            aria-pressed={d.mode === 'readonly'}
          >
            <BookOpen size={20} />
            <strong>Read-only white pages</strong>
            <span className="muted small">Nobody can write through this definition, not even administrators.</span>
          </button>
        </div>
        <Toggle
          checked={d.everyoneCanRead}
          onChange={(v) => {
            // Set by hand: that stands, whichever card is chosen next.
            readBefore.current = null;
            set('everyoneCanRead', v);
          }}
          label="Every signed-in user can read"
          description="Otherwise only administrators and users/groups granted access on the Permissions page."
        />
      </Card>

      <Card title="Display">
        <div className="form-grid">
          <FormRow label="Title attribute" htmlFor="def-title">
            <select id="def-title" className="input select" value={d.titleAttribute} onChange={(e) => set('titleAttribute', e.target.value)}>
              {!formAttrs.includes(d.titleAttribute) && <option value={d.titleAttribute}>{d.titleAttribute}</option>}
              {formAttrs.map((a) => (
                <option key={a} value={a}>
                  {a}
                </option>
              ))}
            </select>
          </FormRow>
          <div />
          <div className="span-2">
            <FormRow label="List columns" htmlFor="def-cols" hint="In display order; the first column links to the entry.">
              <TagSelect id="def-cols" options={formAttrs.length ? formAttrs : allAttrs} values={d.listAttributes} onChange={(v) => set('listAttributes', v)} />
            </FormRow>
          </div>
          <div className="span-2">
            <FormRow label="Quick search attributes" htmlFor="def-search" hint="Substring-matched by the search box.">
              <TagSelect id="def-search" options={formAttrs.length ? formAttrs : allAttrs} values={d.searchAttributes} onChange={(v) => set('searchAttributes', v)} />
            </FormRow>
          </div>
        </div>
      </Card>

      <Card title="Find the signed-in user" subtitle="Used by the “My profile” page to show users their own entries in this directory.">
        <div className="segmented" role="radiogroup" aria-label="Self match">
          {(
            [
              ['none', 'Disabled'],
              ['dn', 'Entry DN is the user’s DN'],
              ['attribute', 'Attribute match'],
            ] as const
          ).map(([t, label]) => (
            <button
              key={t}
              type="button"
              role="radio"
              aria-checked={d.selfMatch.type === t}
              className={cx(d.selfMatch.type === t && 'active')}
              onClick={() => setSelfMatch(t === 'attribute' ? { type: 'attribute', entryAttribute: 'uid', userAttribute: 'uid' } : { type: t })}
            >
              {label}
            </button>
          ))}
        </div>
        {d.selfMatch.type === 'attribute' && (
          <div className="form-grid self-match">
            <FormRow label="Entry attribute" htmlFor="sm-entry" hint="Attribute on entries in this directory, e.g. member, owner, acmeAssignedTo, uid.">
              <TagSelect
                id="sm-entry"
                single
                options={allAttrs}
                values={[d.selfMatch.entryAttribute]}
                onChange={(v) => d.selfMatch.type === 'attribute' && setSelfMatch({ ...d.selfMatch, entryAttribute: v[0] ?? '' })}
              />
            </FormRow>
            <FormRow
              label="equals the user’s"
              htmlFor="sm-user"
              hint='"dn" means the user’s distinguished name. Any other attribute must match exactly one entry, and neither attribute may be self-editable in a self-service form.'
            >
              <TagSelect
                id="sm-user"
                single
                options={['dn', ...allAttrs]}
                values={[d.selfMatch.userAttribute]}
                onChange={(v) => d.selfMatch.type === 'attribute' && setSelfMatch({ ...d.selfMatch, userAttribute: v[0] ?? '' })}
              />
            </FormRow>
          </div>
        )}
      </Card>

      <Card
        title="Group access"
        subtitle="For directories of groups: signed-in users of this LDAP directory can look the groups up and ask to join. The groups’ owners, and anyone who may edit this directory, approve."
      >
        <div className="stack">
          <Toggle
            checked={groups.enabled}
            onChange={(v) => setGroups({ enabled: v })}
            label="Let users find these groups and request access"
            description="Adds a Group access page for users. Approved requests add the user to the group's member field."
          />
          {groups.enabled && (
            <>
              <div className="form-grid">
                <FormRow label="Member field" htmlFor="ga-member" hint="Where approved requests add the user: their DN, or their login name for memberUid.">
                  <select id="ga-member" className="input select" value={groups.memberAttribute ?? ''} onChange={(e) => setGroups({ memberAttribute: e.target.value || undefined })}>
                    <option value="">Automatic (member, uniqueMember or memberUid)</option>
                    {memberFields.map((f) => (
                      <option key={f.attribute} value={f.attribute}>
                        {f.label} ({f.attribute})
                      </option>
                    ))}
                  </select>
                </FormRow>
                <FormRow label="Owner attribute" htmlFor="ga-owner" hint="Names who approves: people, or groups whose members all approve. Default: owner.">
                  <TagSelect
                    id="ga-owner"
                    single
                    options={allAttrs}
                    values={groups.ownerAttribute ? [groups.ownerAttribute] : []}
                    placeholder="owner"
                    onChange={(v) => setGroups({ ownerAttribute: v[0] || undefined })}
                  />
                </FormRow>
                <div className="span-2">
                  <FormRow
                    label="Owner attribute of organizational units"
                    htmlFor="ga-container-owner"
                    hint="The attribute of an organizational unit (or other container) in this namespace that names its owners: people, or groups whose members all count. They create groups directly in their unit and delete the groups directly in it, without write access to this directory. Empty: off. There is no default, because the standard organizationalUnit class has no owner attribute: Active Directory has managedBy, other directories need a schema that allows one."
                  >
                    <TagSelect
                      id="ga-container-owner"
                      single
                      options={allAttrs}
                      values={groups.containerOwnerAttribute ? [groups.containerOwnerAttribute] : []}
                      placeholder="Off"
                      onChange={(v) => setGroups({ containerOwnerAttribute: v[0] || undefined })}
                    />
                  </FormRow>
                </div>
                <div className="span-2">
                  <FormRow
                    label="Groups that take requests"
                    htmlFor="ga-filter"
                    hint="An LDAP filter, e.g. (!(cn=domain admins)). Groups that don't match can be looked up but not requested. Empty: every group."
                  >
                    <input
                      id="ga-filter"
                      className="input mono"
                      placeholder="(objectClass=*)"
                      value={groups.requestFilter ?? ''}
                      onChange={(e) => setGroups({ requestFilter: e.target.value })}
                    />
                  </FormRow>
                </div>
                <div className="span-2">
                  <FormRow
                    label="Open groups"
                    htmlFor="ga-open"
                    hint="An LDAP filter, e.g. (cn=social-*). Among the groups that take requests, those that match are joined at once, without approval: use it only for groups that give no access worth guarding. Empty: no group is open."
                  >
                    <input
                      id="ga-open"
                      className="input mono"
                      placeholder="None"
                      value={groups.openFilter ?? ''}
                      onChange={(e) => setGroups({ openFilter: e.target.value })}
                    />
                  </FormRow>
                </div>
                <FormRow
                  label="Requests expire after (days)"
                  htmlFor="ga-expiry"
                  hint="An open request nobody answered is closed as expired, and the requester can ask again. Empty: never. At most 365."
                >
                  <input
                    id="ga-expiry"
                    className="input"
                    type="number"
                    min={1}
                    max={365}
                    placeholder="Never"
                    value={groups.requestExpiryDays || ''}
                    onChange={(e) => setGroups({ requestExpiryDays: wholeDays(e.target.value, 365) })}
                  />
                </FormRow>
                <FormRow
                  label="Longest membership (days)"
                  htmlFor="ga-max"
                  hint="Requests, joins and members added by owners get an end date no later than this, and the portal removes the member when it has passed. Empty: no limit, and an end date is optional. At most 3650."
                >
                  <input
                    id="ga-max"
                    className="input"
                    type="number"
                    min={1}
                    max={3650}
                    placeholder="No limit"
                    value={groups.maxMembershipDays || ''}
                    onChange={(e) => setGroups({ maxMembershipDays: wholeDays(e.target.value, 3650) })}
                  />
                </FormRow>
              </div>
              <Toggle
                checked={groups.requireReason}
                onChange={(v) => setGroups({ requireReason: v })}
                label="Require a reason"
                description="Requesters must say why they need access."
              />
              <Toggle
                checked={groups.allowLeave}
                onChange={(v) => setGroups({ allowLeave: v })}
                label="Members may leave on their own"
                description="Otherwise they ask the owners to remove them."
              />
              <Toggle
                checked={groups.ownersManageOwners ?? false}
                onChange={(v) => setGroups({ ownersManageOwners: v })}
                label="Owners may add and remove owners"
                description="On the group's page, without write access to this directory. The owner attribute must be a multi-valued field of the form. A group always keeps one owner."
              />
            </>
          )}
        </div>
      </Card>

      <Card
        title="Entry expiry"
        subtitle="For entries that end on a date, such as contractors: each day the sponsor of every entry ending soon is mailed and the entry.expiring webhook event is sent. Sponsors can move the end date out without write access to this directory."
      >
        <div className="form-grid">
          <FormRow label="End date field" htmlFor="ex-date" hint="A field of the form with the format Date. None: expiry is off.">
            <select id="ex-date" className="input select" value={expiry.dateAttribute ?? ''} onChange={(e) => setExpiry({ dateAttribute: e.target.value || undefined })}>
              <option value="">Off</option>
              {dateFields.map((f) => (
                <option key={f.attribute} value={f.attribute}>
                  {f.label} ({f.attribute})
                </option>
              ))}
            </select>
          </FormRow>
          <FormRow label="Sponsor field" htmlFor="ex-sponsor" hint="A field holding the sponsor's DN.">
            <select id="ex-sponsor" className="input select" value={expiry.sponsorAttribute ?? ''} onChange={(e) => setExpiry({ sponsorAttribute: e.target.value || undefined })}>
              <option value="">Choose</option>
              {sponsorFields.map((f) => (
                <option key={f.attribute} value={f.attribute}>
                  {f.label} ({f.attribute})
                </option>
              ))}
            </select>
          </FormRow>
          <FormRow label="Days of warning" htmlFor="ex-warn" hint="The sponsor is told daily from this many days before the end. Default 14.">
            <input id="ex-warn" className="input" type="number" min={1} max={365} value={expiry.warnDays ?? ''} placeholder="14"
              onChange={(e) => setExpiry({ warnDays: e.target.value ? Number(e.target.value) : undefined })} />
          </FormRow>
          <FormRow label="Longest extension (days)" htmlFor="ex-max" hint="A sponsor may set the end date at most this far from today. Default 180.">
            <input id="ex-max" className="input" type="number" min={1} max={3650} value={expiry.maxExtensionDays ?? ''} placeholder="180"
              onChange={(e) => setExpiry({ maxExtensionDays: e.target.value ? Number(e.target.value) : undefined })} />
          </FormRow>
        </div>
      </Card>

      <DnBrowser
        key={browsing ?? 'closed'}
        open={!!browsing}
        initial={d.baseDn}
        directory={chooseDirectory ? ldapDirectory?.id : undefined}
        rootDn={chooseDirectory ? ldapDirectory?.baseDn : undefined}
        onClose={() => setBrowsing(null)}
        onSelect={(dn) => {
          if (browsing === 'base') setD((s) => ({ ...s, baseDn: dn, createContainers: s.createContainers.length ? s.createContainers : [dn] }));
          else if (!d.createContainers.includes(dn)) set('createContainers', [...d.createContainers, dn]);
          setBrowsing(null);
        }}
      />
    </div>
  );
}
