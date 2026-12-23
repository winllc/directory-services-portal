import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { ArrowDown, ArrowUp, ChevronLeft, ChevronRight, Download, Plus, Search, SearchX, Upload } from 'lucide-react';
import type { DirectoryEntry, FormDefinition, FormField, OptionItem } from '@dsp/shared';
import { getAttr, rdnValue } from '@dsp/shared';
import { downloadEntries, useDefinition, useEntries, useFieldLabels } from '../api/hooks';
import { ImportDialog } from '../components/ImportDialog';
import { DefinitionIcon } from '../components/Layout';
import { DirectoryNotFound } from '../components/DirectoryNotFound';
import { FieldValue } from '../components/EntryDetails';
import { Alert, Button, EmptyState, ErrorAlert, PageHeader, Spinner, useDebounced, useToast } from '../components/ui';
import { AccessBadge } from './HomePage';

const PAGE_SIZE = 25;

function columnLabel(form: FormDefinition | undefined, attr: string): string {
  return form?.fields.find((f) => f.attribute.toLowerCase() === attr.toLowerCase())?.label ?? attr;
}

const isLdapDropdown = (f: FormField | undefined): f is FormField => f?.widget === 'dropdown' && f.dropdown?.type === 'ldap';

function Cell({
  entry,
  attr,
  field,
  definitionId,
  labels,
}: {
  entry: DirectoryEntry;
  attr: string;
  field?: FormField;
  definitionId: string;
  labels: Record<string, OptionItem[] | undefined>;
}) {
  const values = getAttr(entry.attributes, attr);
  if (field) {
    return (
      <FieldValue
        field={{ ...field, widget: field.widget === 'textarea' ? 'text' : field.widget }}
        values={values}
        definitionId={definitionId}
        labels={isLdapDropdown(field) ? { options: labels[field.id] } : undefined}
      />
    );
  }
  if (!values.length) return <span className="muted">—</span>;
  return <>{values.join(', ')}</>;
}

export function DirectoryPage() {
  const { slug = '' } = useParams();
  // Remount per directory so the search box state resets.
  return <DirectoryView key={slug} slug={slug} />;
}

function DirectoryView({ slug }: { slug: string }) {
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const q = params.get('q') ?? '';
  const page = Number(params.get('page') ?? 1) || 1;
  const sort = params.get('sort') ?? undefined;
  const order = (params.get('order') as 'asc' | 'desc' | null) ?? 'asc';
  const [search, setSearch] = useState(q);
  const debounced = useDebounced(search, 300);
  const [importing, setImporting] = useState(false);
  const [exporting, setExporting] = useState<'csv' | 'ldif' | null>(null);
  const toast = useToast();

  const def = useDefinition(slug);
  const definition = def.data?.definition;
  const form = def.data?.form;

  const pushed = useRef(debounced);
  // The router gives a new setParams whenever the URL changes. The effect below reads the latest
  // one from here and runs only when the debounced text changes (P2-FEP-07). It used to run on
  // every change of the URL as well; within 300 ms of a navigation that changed the search, the
  // debounced text was still the old one and was written back: a "Next" clicked right after a
  // sidebar link was lost, and a quick Back and Forward ended on the wrong one.
  const latestSetParams = useRef(setParams);
  useLayoutEffect(() => {
    latestSetParams.current = setParams;
  });
  useEffect(() => {
    // Push the debounced search box value into the URL (only when the user typed): opening the
    // page navigates nowhere, so the page keeps its navigation state (e.g. that signing in led here).
    if (pushed.current === debounced) return;
    pushed.current = debounced;
    latestSetParams.current(
      (prev) => {
        if ((prev.get('q') ?? '') === debounced) return prev;
        const next = new URLSearchParams(prev);
        if (debounced) next.set('q', debounced);
        else next.delete('q');
        next.delete('page');
        return next;
      },
      { replace: true },
    );
  }, [debounced]);

  useEffect(() => {
    // The URL's search changed by navigation (a sidebar link, Back), not by typing: the box follows
    // it. Before, it kept the old text, and the next keystroke searched for that text again.
    if (q === pushed.current) return;
    pushed.current = q;
    setSearch(q);
  }, [q]);

  const entries = useEntries(definition?.id, { q, page, pageSize: PAGE_SIZE, sort, order });
  const columns = useMemo(() => definition?.listAttributes ?? [], [definition]);
  // The labels of directory-search drop-down columns, for the whole page at once (not per row).
  const labels = useFieldLabels(
    definition?.id ?? '',
    columns.slice(1).flatMap((c) => {
      const f = form?.fields.find((x) => x.attribute.toLowerCase() === c.toLowerCase());
      return isLdapDropdown(f) ? [{ fieldId: f.id, values: (entries.data?.entries ?? []).flatMap((e) => getAttr(e.attributes, c)) }] : [];
    }),
  );

  const setParam = (updates: Record<string, string | undefined>) => {
    const next = new URLSearchParams(params);
    for (const [k, v] of Object.entries(updates)) {
      if (v === undefined) next.delete(k);
      else next.set(k, v);
    }
    setParams(next);
  };

  const toggleSort = (attr: string) => {
    const current = sort ?? definition?.titleAttribute;
    if (current?.toLowerCase() === attr.toLowerCase()) setParam({ sort: attr, order: order === 'asc' ? 'desc' : 'asc', page: undefined });
    else setParam({ sort: attr, order: 'asc', page: undefined });
  };

  if (def.isLoading) return <Spinner label="Loading directory…" />;
  if (def.error || !definition || !form) return <DirectoryNotFound slug={slug} error={def.error} />;

  const total = entries.data?.total ?? 0;
  // More entries matched than the portal sorts (a directory that doesn't sort): total is how many it read.
  const truncated = entries.data?.truncated ?? false;
  const pages = Math.max(1, Math.ceil(total / PAGE_SIZE));
  const entryLink = (dn: string) => `/d/${definition.slug}/entry?dn=${encodeURIComponent(dn)}`;
  const activeSort = (sort ?? definition.titleAttribute).toLowerCase();
  // One export at a time (P2-FEP-16): the button of the other format started a second one meanwhile.
  const exportAs = async (format: 'csv' | 'ldif') => {
    setExporting(format);
    try {
      const r = await downloadEntries(definition.id, format, q || undefined);
      if (r.truncated) toast.info(`Exported the first ${r.count} matches: refine the search to export the rest.`);
      else toast.success(`Exported ${r.count} ${r.count === 1 ? 'entry' : 'entries'}.`);
    } catch (e) {
      toast.error(e);
    } finally {
      setExporting(null);
    }
  };

  return (
    <div className="page">
      <PageHeader
        icon={<DefinitionIcon icon={definition.icon} size={22} />}
        title={definition.name}
        subtitle={
          <>
            {definition.description && <span>{definition.description} </span>}
            <AccessBadge access={definition.access} mode={definition.mode} />
          </>
        }
        actions={
          <div className="toolbar-actions">
            <Button icon={<Download size={16} />} loading={exporting === 'csv'} disabled={exporting !== null} onClick={() => exportAs('csv')} title={q ? 'Export the matching entries' : 'Export every entry'}>
              Export CSV
            </Button>
            <Button icon={<Download size={16} />} loading={exporting === 'ldif'} disabled={exporting !== null} onClick={() => exportAs('ldif')} title={q ? 'Export the matching entries' : 'Export every entry'}>
              Export LDIF
            </Button>
            {definition.access === 'write' && (
              <>
                <Button icon={<Upload size={16} />} onClick={() => setImporting(true)}>
                  Import
                </Button>
                <Button variant="primary" icon={<Plus size={16} />} onClick={() => navigate(`/d/${definition.slug}/new`)}>
                  New {form.name.toLowerCase()}
                </Button>
              </>
            )}
          </div>
        }
      />
      {definition.access === 'write' && (
        <ImportDialog open={importing} onClose={() => setImporting(false)} definitionId={definition.id} name={definition.name} />
      )}

      <div className="toolbar">
        <div className="search-box">
          <Search size={16} aria-hidden />
          <input
            className="input"
            type="search"
            placeholder={`Search ${definition.searchAttributes.map((a) => columnLabel(form, a).toLowerCase()).join(', ') || 'entries'}…`}
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            aria-label="Search"
          />
        </div>
        <div className="toolbar-meta muted">
          {entries.isFetching ? (
            <span className="spinner spinner-sm" />
          ) : (
            `${total.toLocaleString()}${truncated ? '+' : ''} ${total === 1 && !truncated ? 'entry' : 'entries'}`
          )}
        </div>
      </div>

      {truncated && (
        <Alert tone="warning">
          More than {total.toLocaleString()} entries match, so the list holds the first {total.toLocaleString()} the directory returned, sorted
          among themselves. Refine your search to narrow the results.
        </Alert>
      )}
      <ErrorAlert error={entries.error} />

      <div className="table-wrap">
        <table className="table">
          <thead>
            <tr>
              {columns.map((c) => {
                const isActive = activeSort === c.toLowerCase();
                return (
                  <th key={c} aria-sort={isActive ? (order === 'asc' ? 'ascending' : 'descending') : undefined}>
                    <button type="button" className="th-sort" onClick={() => toggleSort(c)}>
                      {columnLabel(form, c)}
                      {isActive && (order === 'asc' ? <ArrowUp size={14} /> : <ArrowDown size={14} />)}
                    </button>
                  </th>
                );
              })}
            </tr>
          </thead>
          <tbody>
            {entries.data?.entries.map((e) => (
              <tr
                key={e.dn}
                // A click on a link or a control in a cell is that element's alone (P2-FEP-12): an
                // e-mail address clicked in the list opened the mail program and the entry as well.
                onClick={(ev) => !(ev.target as HTMLElement).closest('a, button, input') && navigate(entryLink(e.dn))}
                className="row-link"
              >
                {columns.map((c, i) => (
                  <td key={c}>
                    {i === 0 ? (
                      <Link to={entryLink(e.dn)} onClick={(ev) => ev.stopPropagation()} className="row-title">
                        {getAttr(e.attributes, c)[0] ?? rdnValue(e.dn)}
                      </Link>
                    ) : (
                      <Cell
                        entry={e}
                        attr={c}
                        field={form.fields.find((f) => f.attribute.toLowerCase() === c.toLowerCase())}
                        definitionId={definition.id}
                        labels={labels}
                      />
                    )}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
        {entries.isLoading && <Spinner />}
        {entries.data && entries.data.entries.length === 0 && page > 1 ? (
          // A page past the end (an old link, or entries removed since): say so and offer a way back.
          // Before, it read "This directory is empty", and with one page left there was no pager.
          <EmptyState
            icon={<SearchX size={28} />}
            title="Nothing on this page"
            action={
              <Button size="sm" onClick={() => setParam({ page: total > 0 && pages > 1 ? String(pages) : undefined })}>
                {total > 0 && pages > 1 ? `Go to page ${pages}` : 'Go to page 1'}
              </Button>
            }
          >
            {`Page ${page} is past the end of the list.`}
          </EmptyState>
        ) : entries.data && entries.data.entries.length === 0 && (
          <EmptyState icon={<SearchX size={28} />} title={q ? 'No matches' : 'No entries yet'}>
            {q ? `Nothing matches “${q}”.` : definition.access === 'write' ? 'Create the first entry with the button above.' : 'This directory is empty.'}
          </EmptyState>
        )}
      </div>

      {pages > 1 && (
        <div className="pagination">
          <Button size="sm" icon={<ChevronLeft size={14} />} disabled={page <= 1} onClick={() => setParam({ page: String(page - 1) })}>
            Previous
          </Button>
          <span className="muted">
            Page {page} of {pages}
          </span>
          <Button size="sm" disabled={page >= pages} onClick={() => setParam({ page: String(page + 1) })}>
            Next <ChevronRight size={14} />
          </Button>
        </div>
      )}
    </div>
  );
}
