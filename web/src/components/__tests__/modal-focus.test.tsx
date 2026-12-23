import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import type { AccessRequest, FormDefinition, FormField } from '@dsp/shared';
import { DirectorySearchSelect } from '../DirectorySearchSelect';
import { MembersCard } from '../MembersCard';
import { TagSelect } from '../TagSelect';
import { BulkDecisionDialog, DecisionDialog, RequestAccessDialog } from '../groups/GroupParts';
import { Modal, ToastProvider } from '../ui';

/*
 * FE-01: a dialog moves focus to its first field once, when it opens. Callers that pass a new
 * onClose on every render (most of them) used to re-run that, so each keystroke in a later field
 * sent focus back to the first one and the rest of the text landed there.
 */

const tick = () => new Promise((r) => setTimeout(r, 20));

function Harness({ dismissible = true }: { dismissible?: boolean }) {
  const [open, setOpen] = useState(false);
  const [first, setFirst] = useState('');
  const [second, setSecond] = useState('');
  const [closedBy, setClosedBy] = useState('');
  return (
    <>
      <button type="button" onClick={() => setOpen(true)}>
        Open
      </button>
      <span data-testid="closed-by">{closedBy}</span>
      {/* A new onClose on every render, as most callers pass. */}
      <Modal
        open={open}
        dismissible={dismissible}
        onClose={() => {
          setClosedBy(`close after ${second.length} characters`);
          setOpen(false);
        }}
        title="Edit"
      >
        <label htmlFor="first">First</label>
        <input id="first" value={first} onChange={(e) => setFirst(e.target.value)} />
        <label htmlFor="second">Second</label>
        <input id="second" value={second} onChange={(e) => setSecond(e.target.value)} />
      </Modal>
    </>
  );
}

const providers = (ui: React.ReactNode) => (
  <MemoryRouter>
    <QueryClientProvider client={new QueryClient()}>
      <ToastProvider>{ui}</ToastProvider>
    </QueryClientProvider>
  </MemoryRouter>
);

describe('Modal focus', () => {
  it('focuses the first field once on opening, and typing in another field stays there', async () => {
    const user = userEvent.setup();
    render(<Harness />);
    await user.click(screen.getByRole('button', { name: 'Open' }));
    await tick();
    expect(document.activeElement).toBe(screen.getByLabelText('First'));

    const second = screen.getByLabelText('Second') as HTMLInputElement;
    await user.click(second);
    await user.keyboard('hello world');
    await tick();
    expect(second.value).toBe('hello world');
    expect((screen.getByLabelText('First') as HTMLInputElement).value).toBe('');
    expect(document.activeElement).toBe(second);
  });

  it('Escape calls the latest onClose and gives focus back to what opened the dialog', async () => {
    const user = userEvent.setup();
    render(<Harness />);
    const opener = screen.getByRole('button', { name: 'Open' });
    await user.click(opener);
    await tick();
    await user.click(screen.getByLabelText('Second'));
    await user.keyboard('abc');
    await user.keyboard('{Escape}');
    await tick();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    // The onClose of the last render (it saw all three characters), not of the first.
    expect(screen.getByTestId('closed-by')).toHaveTextContent('close after 3 characters');
    expect(document.activeElement).toBe(opener);
  });

  it('a dialog that is not dismissible ignores Escape', async () => {
    const user = userEvent.setup();
    render(<Harness dismissible={false} />);
    await user.click(screen.getByRole('button', { name: 'Open' }));
    await tick();
    await user.keyboard('{Escape}');
    await tick();
    expect(screen.getByRole('dialog')).toBeInTheDocument();
  });
});

describe('Dialogs that re-render on each keystroke', () => {
  it('MembersCard: text typed into Remove stays in Remove', async () => {
    const user = userEvent.setup();
    const form = {
      id: 'f',
      name: 'g',
      fields: [{ attribute: 'member', label: 'Members', multiValued: true, type: 'text' }],
    } as unknown as FormDefinition;
    render(providers(<MembersCard definitionId="d" dn="cn=g,dc=x" form={form} attributes={{ member: [] }} canWrite />));
    await user.click(screen.getByRole('button', { name: /change members in bulk/i }));
    await tick();
    const remove = screen.getByLabelText('Remove') as HTMLTextAreaElement;
    await user.click(remove);
    await user.keyboard('uid=a,dc=x');
    await tick();
    expect(remove.value).toBe('uid=a,dc=x');
    expect((screen.getByLabelText('Add') as HTMLTextAreaElement).value).toBe('');
    expect(document.activeElement).toBe(remove);
  });

  it('DecisionDialog: a note typed after the end date field stays in the note', async () => {
    const user = userEvent.setup();
    const request = {
      id: 'r1',
      requester: 'jane',
      requesterName: 'Jane',
      groupName: 'Admins',
      status: 'pending',
    } as unknown as AccessRequest;
    render(providers(<DecisionDialog request={request} approve onClose={() => undefined} />));
    await tick();
    const note = screen.getByLabelText(/note/i) as HTMLTextAreaElement;
    await user.click(note);
    await user.keyboard('ok then');
    await tick();
    expect(note.value).toBe('ok then');
    expect(document.activeElement).toBe(note);
  });
});

/*
 * P2-FEC-09: a dialog stays open while its change is on its way. Escape, a click outside, the
 * close button and Cancel used to close it and let go of the running change: it was applied or
 * refused on the server, and the user was told neither.
 */
describe('A dialog whose change is on its way', () => {
  afterEach(() => vi.unstubAllGlobals());

  /** A server that answers when the test says so. */
  function slowServer() {
    const state = { sent: [] as string[], answer: (_body: unknown, _status?: number) => undefined as void };
    vi.stubGlobal(
      'fetch',
      vi.fn(
        (url: string) =>
          new Promise<Response>((resolve) => {
            state.sent.push(url);
            state.answer = (body, status = 200) => resolve(new Response(JSON.stringify(body), { status }));
          }),
      ),
    );
    return state;
  }

  const request = { id: 'r1', requester: 'jane', requesterName: 'Jane', groupName: 'Admins', status: 'pending' } as unknown as AccessRequest;

  /** Escape, a click outside and Cancel: none of them closes the dialog now. */
  async function tryToClose(user: ReturnType<typeof userEvent.setup>) {
    expect(screen.getByRole('button', { name: 'Cancel' })).toBeDisabled();
    expect(screen.queryByRole('button', { name: 'Close' })).not.toBeInTheDocument();
    await user.keyboard('{Escape}');
    await user.click(screen.getByRole('button', { name: 'Cancel' }));
    await user.pointer({ keys: '[MouseLeft]', target: document.querySelector('.modal-backdrop')! });
    await tick();
    expect(screen.getByRole('dialog')).toBeInTheDocument();
  }

  it('MembersCard: stays open until the change is answered, then says what was done', async () => {
    const user = userEvent.setup();
    const server = slowServer();
    const form = { id: 'f', name: 'g', fields: [{ attribute: 'member', label: 'Members', multiValued: true, type: 'text' }] } as unknown as FormDefinition;
    render(providers(<MembersCard definitionId="d" dn="cn=g,dc=x" form={form} attributes={{ member: [] }} canWrite />));
    await user.click(screen.getByRole('button', { name: /change members in bulk/i }));
    await tick();
    await user.type(screen.getByLabelText('Add'), 'uid=a,dc=x');
    await user.click(screen.getByRole('button', { name: 'Apply' }));
    expect(server.sent).toHaveLength(1);

    await tryToClose(user);

    await act(async () => server.answer({ added: ['uid=a,dc=x'], removed: [] }));
    expect(await screen.findByText('1 added, 0 removed.')).toBeInTheDocument();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    // The lines that were applied are gone: opening the dialog again does not offer them once more.
    await user.click(screen.getByRole('button', { name: /change members in bulk/i }));
    expect(screen.getByLabelText('Add')).toHaveValue('');
  });

  it("MembersCard: the server's refusal is shown in the dialog", async () => {
    const user = userEvent.setup();
    const server = slowServer();
    const form = { id: 'f', name: 'g', fields: [{ attribute: 'member', label: 'Members', multiValued: true, type: 'text' }] } as unknown as FormDefinition;
    render(providers(<MembersCard definitionId="d" dn="cn=g,dc=x" form={form} attributes={{ member: [] }} canWrite />));
    await user.click(screen.getByRole('button', { name: /change members in bulk/i }));
    await tick();
    await user.type(screen.getByLabelText('Add'), 'uid=a,dc=x');
    await user.click(screen.getByRole('button', { name: 'Apply' }));
    await user.keyboard('{Escape}');

    await act(async () => server.answer({ error: 'The directory refused the change' }, 500));
    expect(await screen.findByText('The directory refused the change')).toBeInTheDocument();
    expect(screen.getByLabelText('Add')).toHaveValue('uid=a,dc=x');
    // Answered: the dialog can be closed again.
    expect(screen.getByRole('button', { name: 'Cancel' })).toBeEnabled();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('RequestAccessDialog: stays open until the request is answered', async () => {
    const user = userEvent.setup();
    const server = slowServer();
    function Page() {
      const [open, setOpen] = useState(true);
      return <RequestAccessDialog group={{ definitionId: 'd', dn: 'cn=lab,dc=x', name: 'Lab' }} requireReason={false} open={open} onClose={() => setOpen(false)} />;
    }
    render(providers(<Page />));
    await tick();
    await user.click(screen.getByRole('button', { name: 'Send request' }));
    expect(server.sent).toHaveLength(1);

    await tryToClose(user);

    await act(async () => server.answer({ id: 'r9', status: 'pending' }));
    expect(await screen.findByText('Asked to join Lab. Its owners will decide.')).toBeInTheDocument();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('DecisionDialog: stays open until the decision is answered', async () => {
    const user = userEvent.setup();
    const server = slowServer();
    function Page() {
      const [deciding, setDeciding] = useState<AccessRequest | null>(request);
      return <DecisionDialog request={deciding} approve onClose={() => setDeciding(null)} />;
    }
    render(providers(<Page />));
    await tick();
    await user.click(screen.getByRole('button', { name: 'Approve and add' }));
    expect(server.sent).toHaveLength(1);

    await tryToClose(user);

    await act(async () => server.answer({ id: 'r1', status: 'approved' }));
    expect(await screen.findByText('Jane was added to Admins.')).toBeInTheDocument();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('BulkDecisionDialog: stays open until it can say what was decided', async () => {
    const user = userEvent.setup();
    const server = slowServer();
    function Page() {
      const [open, setOpen] = useState(true);
      return open ? <BulkDecisionDialog requests={[request]} approve onClose={() => setOpen(false)} /> : null;
    }
    render(providers(<Page />));
    await tick();
    await user.click(screen.getByRole('button', { name: 'Approve and add 1' }));
    expect(server.sent).toHaveLength(1);

    await tryToClose(user);

    await act(async () => server.answer({ decided: 0, results: [{ id: 'r1', ok: false, error: 'Jane is no longer in the directory' }] }));
    expect(await screen.findByText(/Jane is no longer in the directory/)).toBeInTheDocument();
    expect(screen.getByText('0 of 1 request was approved.')).toBeInTheDocument();
  });
});

/*
 * P2-FEC-10: Tab stays inside an open dialog (it used to walk on into the covered page, where
 * links and buttons could be used unseen), and Escape pressed in a picker with its list open closes
 * the list, not the dialog around it too.
 */
describe('Keyboard focus in a dialog', () => {
  function Page({ second = false }: { second?: boolean }) {
    return (
      <>
        <a href="#before">Before</a>
        <Harness />
        {second && (
          <Modal open onClose={() => undefined} title="On top">
            <button type="button">Yes</button>
            <button type="button">No</button>
          </Modal>
        )}
        <a href="#after">After</a>
      </>
    );
  }

  it('Tab from the last control goes to the first, and Shift+Tab back', async () => {
    const user = userEvent.setup();
    render(<Page />);
    await user.click(screen.getByRole('button', { name: 'Open' }));
    await tick();
    const first = screen.getByRole('button', { name: 'Close' });
    const last = screen.getByLabelText('Second');
    last.focus();
    await user.tab();
    // Before: the link after the dialog, in the covered page.
    expect(document.activeElement).toBe(first);
    await user.tab({ shift: true });
    expect(document.activeElement).toBe(last);
    // In between, Tab moves as usual.
    await user.tab({ shift: true });
    expect(document.activeElement).toBe(screen.getByLabelText('First'));
  });

  it('Tab with the focus outside the dialog brings it in', async () => {
    const user = userEvent.setup();
    render(<Page />);
    await user.click(screen.getByRole('button', { name: 'Open' }));
    await tick();
    (document.activeElement as HTMLElement).blur();
    expect(document.activeElement).toBe(document.body);
    await user.tab();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Close' }));
    screen.getByRole('link', { name: 'After' }).focus();
    await user.tab({ shift: true });
    expect(document.activeElement).toBe(screen.getByLabelText('Second'));
  });

  it('of two dialogs, the one on top keeps the focus', async () => {
    const user = userEvent.setup();
    const view = render(<Page />);
    await user.click(screen.getByRole('button', { name: 'Open' }));
    await tick();
    view.rerender(<Page second />);
    await tick();
    const top = within(screen.getByRole('dialog', { name: 'On top' }));
    top.getByRole('button', { name: 'No' }).focus();
    await user.tab();
    expect(document.activeElement).toBe(top.getByRole('button', { name: 'Close' }));
    await user.tab({ shift: true });
    expect(document.activeElement).toBe(top.getByRole('button', { name: 'No' }));
  });

  function Editor({ children }: { children: (values: string[], set: (v: string[]) => void) => React.ReactNode }) {
    const [open, setOpen] = useState(true);
    const [name, setName] = useState('');
    const [values, setValues] = useState<string[]>([]);
    return (
      <Modal open={open} onClose={() => setOpen(false)} title="Object class">
        <label htmlFor="oc-name">Name</label>
        <input id="oc-name" value={name} onChange={(e) => setName(e.target.value)} />
        {children(values, setValues)}
      </Modal>
    );
  }

  it('Escape in a chip picker with its list open closes the list and leaves the dialog open', async () => {
    const user = userEvent.setup();
    render(<Editor>{(values, set) => <TagSelect id="oc-must" options={['cn', 'sn', 'mail']} values={values} onChange={set} placeholder="Required attributes" />}</Editor>);
    await tick();
    await user.type(screen.getByLabelText('Name'), 'examplePerson');
    await user.click(screen.getByRole('combobox'));
    expect(screen.getByRole('listbox')).toBeInTheDocument();

    await user.keyboard('{Escape}');
    expect(screen.queryByRole('listbox')).not.toBeInTheDocument();
    // Before: the dialog was gone too, with the name typed into it.
    expect(screen.getByRole('dialog')).toBeInTheDocument();
    expect(screen.getByLabelText('Name')).toHaveValue('examplePerson');

    // With no list to close, Escape closes the dialog as before.
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('Escape in a directory search with its list open closes the list and leaves the dialog open', async () => {
    const user = userEvent.setup();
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
    render(providers(<Editor>{(values, set) => <DirectorySearchSelect field={field} values={values} onChange={set} definitionId="def-staff" minChars={2} id="manager" />}</Editor>));
    await tick();
    await user.click(screen.getByRole('combobox'));
    expect(screen.getByRole('listbox')).toHaveTextContent('Type 2 more characters to search');

    await user.keyboard('{Escape}');
    expect(screen.queryByRole('listbox')).not.toBeInTheDocument();
    expect(screen.getByRole('dialog')).toBeInTheDocument();
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });
});
