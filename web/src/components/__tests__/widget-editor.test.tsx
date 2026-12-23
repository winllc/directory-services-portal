import { useState } from 'react';
import { describe, expect, it } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { MetricSource, MetricWidget } from '@dsp/shared';
import { WidgetEditor } from '../metrics/WidgetEditor';
import { normalizeWidget } from '../metrics/widgets';

/*
 * P2-FEC-05: what is typed into the chart editor stays as typed. The editor used to tidy the chart
 * on every keystroke: a space typed at the end of the filter was removed at once, so
 * "(title=Software Engineer)" became "(title=SoftwareEngineer)", and the number boxes were brought
 * into range digit by digit.
 */

const source: MetricSource = {
  id: 'def-staff',
  name: 'Staff',
  slug: 'staff',
  attributes: [
    { attribute: 'title', label: 'Title', source: 'form', multiValued: false },
    { attribute: 'employeeNumber', label: 'Number', source: 'form', multiValued: false },
    { attribute: 'createTimestamp', label: 'Created', source: 'operational', multiValued: false },
  ],
};

/** The editor with its chart held in state, as the explorer and the chart dialog hold it. */
function Harness({ start }: { start: MetricWidget }) {
  const [w, setW] = useState(start);
  return (
    <>
      <WidgetEditor value={w} onChange={setW} sources={[source]} />
      <output data-testid="state">{JSON.stringify(w)}</output>
    </>
  );
}

const state = () => JSON.parse(screen.getByTestId('state').textContent ?? '{}') as MetricWidget;
const breakdown: MetricWidget = { title: 'Titles', definitionId: 'def-staff', kind: 'distribution', attribute: 'title', chart: 'bar' };

describe('the chart editor', () => {
  it('keeps the spaces typed into the filter', async () => {
    const user = userEvent.setup();
    render(<Harness start={breakdown} />);
    await user.click(screen.getByRole('button', { name: /Only count some entries/ }));
    const filter = screen.getByLabelText('Extra filter');
    await user.type(filter, '(title=Software Engineer)');
    expect(filter).toHaveValue('(title=Software Engineer)');
    expect(state().filter).toBe('(title=Software Engineer)');

    await user.clear(filter);
    await user.type(filter, '(&(ou=Human Resources)(l=New York)) ');
    expect(filter).toHaveValue('(&(ou=Human Resources)(l=New York)) ');
    // What is computed, saved and put in a link is tidied where it leaves the editor.
    expect(normalizeWidget(state()).filter).toBe('(&(ou=Human Resources)(l=New York))');
  });

  it('takes a number as it is typed and brings it into range when the box is left', async () => {
    const user = userEvent.setup();
    render(<Harness start={{ ...breakdown, kind: 'numeric', attribute: 'employeeNumber', chart: 'column' }} />);
    const bins = screen.getByLabelText('Histogram bins');
    // "1" is below the least value of 2: before, it became 2 at once and the box then read 25.
    await user.type(bins, '15');
    expect(bins).toHaveValue(15);
    expect(state().bins).toBe(15);

    await user.clear(bins);
    await user.type(bins, '400');
    expect(bins).toHaveValue(400);
    expect(state().bins).toBe(40); // the last value in range that was typed
    await user.tab();
    expect(bins).toHaveValue(50);
    expect(state().bins).toBe(50);

    await user.clear(bins);
    await user.tab();
    expect(bins).toHaveValue(null);
    expect(state()).not.toHaveProperty('bins');
  });

  // A number box takes more than digits: each of these emptied the setting when the box was left.
  it.each([
    ['-5', 2],
    ['3.5', 4],
    ['1e3', 50],
    ['12.0', 12],
    ['0', 2],
  ])('brings %s into range when the box is left', (typed, becomes) => {
    render(<Harness start={{ ...breakdown, kind: 'numeric', attribute: 'employeeNumber', chart: 'column', bins: 20 }} />);
    const bins = screen.getByLabelText('Histogram bins');
    fireEvent.change(bins, { target: { value: typed } });
    fireEvent.blur(bins);
    expect(bins).toHaveValue(becomes);
    expect(state().bins).toBe(becomes);
  });

  it('lets a box that shows a default be emptied and filled again', async () => {
    const user = userEvent.setup();
    render(<Harness start={breakdown} />);
    const top = screen.getByLabelText('Show the top');
    expect(top).toHaveValue(10);
    await user.clear(top);
    // Before, the box snapped back to 10 here, so 25 could only be typed as 1025.
    expect(top).toHaveValue(null);
    await user.type(top, '25');
    expect(top).toHaveValue(25);
    expect(state().limit).toBe(25);
    await user.clear(top);
    await user.tab();
    expect(top).toHaveValue(10);
    expect(state()).not.toHaveProperty('limit');
  });
});
