import { useState } from 'react';
import { ChevronRight, CornerLeftUp, FolderTree } from 'lucide-react';
import { isDnUnder, parentDnOrNull } from '@dsp/shared';
import { useBrowse, useServerInfo } from '../api/hooks';
import { Button, ErrorAlert, Modal, Spinner } from './ui';

/**
 * Modal that lets administrators walk the directory tree and pick a DN. `directory`: the LDAP
 * directory to browse (none: the first), whose base DN is `rootDn` (none: the signed-in user's).
 */
export function DnBrowser({
  open,
  initial,
  onSelect,
  onClose,
  directory,
  rootDn,
}: {
  open: boolean;
  initial?: string;
  onSelect: (dn: string) => void;
  onClose: () => void;
  directory?: string;
  rootDn?: string;
}) {
  const info = useServerInfo();
  const root = rootDn ?? info.data?.baseDn;
  const [base, setBase] = useState(initial || '');
  const current = base || root || '';
  const q = useBrowse(current, open && !!current, directory);
  // "Up" stays within the base DN, compared as DNs (spacing, case, the order of a multi-valued
  // RDN), not as text (FE-12); without a known base, up to the top.
  const parent = parentDnOrNull(current);
  const up = parent && (!root || isDnUnder(current, root, true)) ? parent : null;

  return (
    <Modal
      open={open}
      onClose={onClose}
      title="Browse directory"
      wide
      footer={
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" onClick={() => onSelect(current)} disabled={!current}>
            Use this DN
          </Button>
        </>
      }
    >
      <div className="browser-path">
        <FolderTree size={16} />
        <code>{current}</code>
        {up && (
          <Button size="sm" variant="ghost" icon={<CornerLeftUp size={14} />} onClick={() => setBase(up)}>
            Up
          </Button>
        )}
      </div>
      <ErrorAlert error={q.error} />
      {q.isLoading && <Spinner />}
      <ul className="browser-list">
        {q.data?.children.map((c) => (
          <li key={c.dn}>
            <button type="button" onClick={() => setBase(c.dn)}>
              <span>
                <strong>{c.name}</strong>
                <span className="muted small"> {c.objectClasses.filter((o) => o !== 'top').join(', ')}</span>
              </span>
              <ChevronRight size={16} />
            </button>
          </li>
        ))}
        {q.data && q.data.children.length === 0 && <li className="muted empty-inline">No child entries.</li>}
      </ul>
      {/* The server stops at a number of children: said, or the list looks like all of them (P2-FEC-16). */}
      {q.data?.truncated && (
        <p className="muted small" role="status">
          Only the first {q.data.children.length} entries are shown; this container has more.
        </p>
      )}
    </Modal>
  );
}
