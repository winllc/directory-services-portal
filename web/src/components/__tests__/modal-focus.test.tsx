import { useState } from 'react';
import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import type { AccessRequest, FormDefinition } from '@dsp/shared';
import { MembersCard } from '../MembersCard';
import { DecisionDialog } from '../groups/GroupParts';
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
