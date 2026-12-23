import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import { LineChart } from '../charts/LineChart';

/*
 * P2-FEC-11: a line chart whose data gets shorter while one of its points is highlighted. The
 * chart stays the same when its rows are replaced (the previous result is shown until the new one
 * arrives), so the highlighted index of 24 months was read from the 6 that replaced them and the
 * page ended in the error screen.
 */

const months = (n: number) => Array.from({ length: n }, (_, i) => ({ key: `m${i}`, label: `Month ${i + 1}`, value: 10 + i }));

const width = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'clientWidth');
beforeAll(() => {
  // jsdom lays nothing out: give the chart a width to draw in.
  Object.defineProperty(HTMLElement.prototype, 'clientWidth', { configurable: true, get: () => 600 });
  globalThis.ResizeObserver = class {
    observe() {}
    unobserve() {}
    disconnect() {}
  } as unknown as typeof ResizeObserver;
  // No canvas in jsdom: text widths are estimated.
  HTMLCanvasElement.prototype.getContext = (() => null) as unknown as typeof HTMLCanvasElement.prototype.getContext;
});
afterAll(() => {
  if (width) Object.defineProperty(HTMLElement.prototype, 'clientWidth', width);
});

/** The pointer over the chart at `x` (jsdom has no PointerEvent: a mouse event of that type carries the position). */
const pointAt = (chart: Element, x: number) => fireEvent(chart, new MouseEvent('pointermove', { bubbles: true, clientX: x, clientY: 50 }));

describe('LineChart', () => {
  it('still draws when its data gets shorter under the pointer', () => {
    const view = render(<LineChart rows={months(24)} label="New entries" />);
    const chart = screen.getByRole('img', { name: /New entries/ });
    // The pointer rests near the right edge: a point late in the series is highlighted.
    pointAt(chart, 500);
    const readout = screen.getByRole('status');
    const pointed = Number(/Month (\d+)/.exec(readout.textContent ?? '')![1]);
    expect(pointed).toBeGreaterThan(6);
    expect(chart.querySelector('.viz-crosshair')).not.toBeNull();

    // "Show the last 6" from the keyboard: before, this render threw.
    view.rerender(<LineChart rows={months(6)} label="New entries" />);
    expect(screen.getByRole('img', { name: /New entries/ })).toBeInTheDocument();
    // The point that was highlighted is gone, and so are its marker and readout.
    expect(chart.querySelector('.viz-crosshair')).toBeNull();
    expect(screen.queryByRole('status')).not.toBeInTheDocument();

    // Moving the pointer highlights a point of the new series.
    pointAt(chart, 500);
    expect(screen.getByRole('status')).toHaveTextContent(/Month [1-6]$/);
  });

  it('highlights nothing when there is nothing to show', () => {
    render(<LineChart rows={[]} label="New entries" />);
    const chart = screen.getByRole('img', { name: /New entries/ });
    // Before: reading the first of no rows threw in the handler.
    expect(() => pointAt(chart, 300)).not.toThrow();
    expect(screen.queryByRole('status')).not.toBeInTheDocument();
  });
});
