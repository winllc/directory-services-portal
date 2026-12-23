import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import type { FormField } from '@dsp/shared';
import { FieldValue } from '../EntryDetails';

/*
 * P2-FEC-08: the labels of a field's stored values are asked for 50 values at a time. One request
 * for all of them was refused by the server above 200 values ("Too many values"), so a group with
 * more members showed their raw values; and each member added or removed in the edit form asked
 * for every label again.
 */

const member = {
  id: 'f-member',
  attribute: 'member',
  label: 'Members',
  widget: 'dropdown',
  multiValued: true,
  required: false,
  readOnly: false,
  selfEditable: false,
  dropdown: { type: 'ldap', baseDn: 'ou=people,dc=x', scope: 'one', filter: '(objectClass=person)', valueAttribute: 'dn', labelAttribute: 'cn' },
} as unknown as FormField;

const dn = (i: number) => `uid=u${String(i).padStart(3, '0')},ou=people,dc=x`;
const name = (value: string) => `Person ${/^uid=u(\d+)/.exec(value)![1]}`;

/** The directory's label endpoint, with the server's limit of 200 values a request. */
function server() {
  const asked: string[][] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string) => {
      const values = new URL(input, 'http://localhost').searchParams.getAll('value');
      asked.push(values);
      if (values.length > 200) return new Response(JSON.stringify({ error: 'Too many values' }), { status: 400 });
      return new Response(JSON.stringify({ options: values.map((value) => ({ value, label: name(value) })), truncated: false }), { status: 200 });
    }),
  );
  return asked;
}

afterEach(() => vi.unstubAllGlobals());

describe('labels of a multi-valued directory drop down', () => {
  it('are asked for 50 values at a time, and only for values not asked for before', async () => {
    const asked = server();
    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const show = (values: string[]) => (
      <QueryClientProvider client={qc}>
        <FieldValue field={member} values={values} definitionId="def-groups" />
      </QueryClientProvider>
    );
    const members = Array.from({ length: 201 }, (_, i) => dn(i));
    const view = render(show(members));

    // Before: one request with 201 values, refused, and every member shown by its DN.
    expect(await screen.findByText('Person 200')).toBeInTheDocument();
    expect(screen.getByText('Person 000')).toBeInTheDocument();
    expect(screen.getByText('Person 137')).toBeInTheDocument();
    expect(asked).toHaveLength(5);
    expect(asked.map((a) => a.length).sort((a, b) => a - b)).toEqual([1, 50, 50, 50, 50]);
    expect(new Set(asked.flat())).toEqual(new Set(members));

    // A member is added (the edit form): its label is asked for, nobody else's.
    view.rerender(show([dn(500), ...members]));
    expect(await screen.findByText('Person 500')).toBeInTheDocument();
    expect(asked).toHaveLength(6);
    expect(asked[5]).toEqual([dn(500)]);
    expect(screen.getByText('Person 137')).toBeInTheDocument();

    // A member is removed: nothing is asked.
    view.rerender(show([dn(500), ...members.filter((m) => m !== dn(137))]));
    await waitFor(() => expect(screen.queryByText('Person 137')).not.toBeInTheDocument());
    expect(screen.getByText('Person 136')).toBeInTheDocument();
    expect(asked).toHaveLength(6);
  });
});

/*
 * P2-FEC-16: an e-mail address is shown as a link written from the directory's value. Written as
 * it is, a value such as "a@b.c?cc=…&body=…" made a link that filled in more than the recipient.
 */
describe('an e-mail address shown as a link', () => {
  const mail = { id: 'f-mail', attribute: 'mail', label: 'E-mail', widget: 'text', format: 'email', multiValued: true, required: false, readOnly: false, selfEditable: false } as FormField;

  it('leads to that address only, whatever the value holds', () => {
    render(
      <QueryClientProvider client={new QueryClient()}>
        <FieldValue field={mail} values={['alice@example.com', 'a@b.c?cc=x@y.z&body=Pay now', 'first+tag@example.com']} definitionId="def-staff" />
      </QueryClientProvider>,
    );
    const href = (text: string) => screen.getByRole('link', { name: text }).getAttribute('href');
    expect(href('alice@example.com')).toBe('mailto:alice@example.com');
    expect(href('a@b.c?cc=x@y.z&body=Pay now')).toBe('mailto:a@b.c%3Fcc%3Dx@y.z%26body%3DPay%20now');
    expect(href('first+tag@example.com')).toBe('mailto:first%2Btag@example.com');
  });
});
