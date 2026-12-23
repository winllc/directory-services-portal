import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import type { FormField, ImportResult } from '@dsp/shared';
import { DirectorySearchSelect } from '../DirectorySearchSelect';
import { ImportDialog } from '../ImportDialog';

/*
 * Forms that answer the user before the server has: Enter in a directory search picks a match for
 * what is typed, not for the text before it (FE-05); an import that is running can't be closed,
 * restarted or reset under it (FE-03).
 */

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
const client = () => new QueryClient({ defaultOptions: { queries: { retry: false } } });

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('a directory search drop down', () => {
  const field = {
    id: 'manager',
    attribute: 'manager',
    label: 'Manager',
    widget: 'dropdown',
    multiValued: false,
    required: false,
    readOnly: false,
    selfEditable: false,
    dropdown: { type: 'ldap', baseDn: 'ou=people,dc=x', scope: 'one', filter: '(objectClass=person)', valueAttribute: 'uid', labelAttribute: 'cn' },
  } as unknown as FormField;

  function Picker({ onPick }: { onPick: (v: string[]) => void }) {
    const [values, setValues] = useState<string[]>([]);
    return (
      <DirectorySearchSelect
        field={field}
        values={values}
        onChange={(v) => {
          setValues(v);
          onPick(v);
        }}
        definitionId="def-staff"
        minChars={2}
        id="manager"
      />
    );
  }

  /*
   * P2-FEC-16: the list closes a moment after the field loses the focus (so that a click on an
   * option still lands). The timer was not dropped when the focus came back within that moment,
   * as after removing a chip, and closed the list under someone typing.
   */
  it('keeps its list open when the focus comes back before the list has closed', () => {
    vi.useFakeTimers();
    try {
      render(
        <QueryClientProvider client={client()}>
          <Picker onPick={() => undefined} />
        </QueryClientProvider>,
      );
      const input = screen.getByRole('combobox');
      fireEvent.focus(input);
      expect(input).toHaveAttribute('aria-expanded', 'true');
      fireEvent.blur(input);
      act(() => void vi.advanceTimersByTime(100));
      fireEvent.focus(input);
      act(() => void vi.advanceTimersByTime(500));
      expect(input).toHaveAttribute('aria-expanded', 'true');

      // Left for good, it closes as before.
      fireEvent.blur(input);
      act(() => void vi.advanceTimersByTime(200));
      expect(input).toHaveAttribute('aria-expanded', 'false');
    } finally {
      vi.useRealTimers();
    }
  });

  it('ignores Enter until the results answer what is typed', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string) => {
        const q = new URLSearchParams(url.split('?')[1]).get('q');
        const people: Record<string, string> = { al: 'alice', bo: 'bob' };
        return json({ options: people[q ?? ''] ? [{ value: people[q!], label: people[q!] }] : [], truncated: false });
      }),
    );
    const picked: string[][] = [];
    render(
      <QueryClientProvider client={client()}>
        <Picker onPick={(v) => picked.push(v)} />
      </QueryClientProvider>,
    );
    const input = screen.getByRole('combobox');
    fireEvent.change(input, { target: { value: 'al' } });
    expect(await screen.findByText('alice')).toBeInTheDocument();

    // "bo" typed and Enter pressed at once: alice is still listed while the search catches up.
    fireEvent.change(input, { target: { value: 'bo' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    // Before: alice was picked.
    expect(picked).toEqual([]);

    expect(await screen.findByText('bob')).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByText('alice')).not.toBeInTheDocument());
    fireEvent.keyDown(input, { key: 'Enter' });
    expect(picked).toEqual([['bob']]);
  });
});

describe('the import dialog', () => {
  const result = (dryRun: boolean): ImportResult => ({ format: 'csv', mode: 'upsert', dryRun, total: 1, created: 1, updated: 0, unchanged: 0, failed: 0, rows: [] });

  it('cannot be closed or restarted while a check runs', async () => {
    let answer: (r: Response) => void = () => undefined;
    const imports: string[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn((url: string) => {
        imports.push(url);
        return new Promise<Response>((resolve) => (answer = resolve));
      }),
    );
    const onClose = vi.fn();
    render(
      <QueryClientProvider client={client()}>
        <ImportDialog open onClose={onClose} definitionId="def-staff" name="Staff" />
      </QueryClientProvider>,
    );
    const file = new File(['uid,cn\nalice,Alice\n'], 'people.csv', { type: 'text/csv' });
    fireEvent.change(screen.getByLabelText(/file/i), { target: { files: [file] } });
    const check = screen.getByRole('button', { name: /check file/i });
    await waitFor(() => expect(check).toBeEnabled());
    fireEvent.click(check);
    await waitFor(() => expect(imports).toHaveLength(1));

    // Before: Escape and Cancel closed the dialog, dropping the running check's result, and the
    // check could be started again.
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(onClose).not.toHaveBeenCalled();
    expect(screen.getByRole('button', { name: /cancel/i })).toBeDisabled();
    expect(screen.getByRole('button', { name: /check file/i })).toBeDisabled();
    expect(screen.getByLabelText(/file/i)).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: /cancel/i }));
    expect(onClose).not.toHaveBeenCalled();
    expect(imports).toHaveLength(1);

    await act(async () => answer(json(result(true))));
    expect(await screen.findByText('Check:')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /cancel/i })).toBeEnabled();
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
