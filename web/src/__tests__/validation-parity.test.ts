import { describe, expect, it } from 'vitest';
import raw from '../../../shared/fixtures/validation-parity.json?raw';
import { browserPattern, lintForm, validateFieldValues, type FormDefinition, type FormField, type TextFormat } from '@dsp/shared';

/*
 * The browser judges form values as the server does (FE-04). Both sides read the same cases
 * (shared/fixtures/validation-parity.json); ValidationParityTest checks the server against them.
 * A pattern the browser can't read the way Java does is not checked as values are typed: every
 * value passes here, and the server checks it on save.
 */

interface PatternCase {
  pattern: string;
  browser: 'checks' | 'skips';
  accept: string[];
  reject: string[];
  why?: string;
}
interface Fixture {
  patterns: PatternCase[];
  formats: Record<string, { accept: string[]; reject: string[] }>;
}

const fixture = JSON.parse(raw) as Fixture;

const field = (format?: TextFormat, pattern?: string): FormField => ({
  id: 'f',
  attribute: 'description',
  label: 'Value',
  widget: 'text',
  multiValued: false,
  required: false,
  readOnly: false,
  selfEditable: false,
  format,
  pattern,
});

const show = (v: string) => JSON.stringify(v);

describe('the browser judges values as the server does', () => {
  for (const c of fixture.patterns) {
    it(`pattern ${c.pattern} (${c.browser})`, () => {
      const f = field(undefined, c.pattern);
      if (c.browser === 'skips') {
        expect(browserPattern(c.pattern), 'the browser should leave this pattern to the server').toBeNull();
        for (const v of [...c.accept, ...c.reject]) expect(validateFieldValues(f, [v]), show(v)).toBeUndefined();
        return;
      }
      expect(browserPattern(c.pattern), 'the browser should check this pattern').not.toBeNull();
      for (const v of c.accept) expect(validateFieldValues(f, [v]), show(v)).toBeUndefined();
      for (const v of c.reject) expect(validateFieldValues(f, [v]), show(v)).toMatch(/does not match/);
    });
  }

  for (const [format, values] of Object.entries(fixture.formats)) {
    it(`format ${format}`, () => {
      const f = field(format as TextFormat);
      for (const v of values.accept) expect(validateFieldValues(f, [v]), show(v)).toBeUndefined();
      for (const v of values.reject) expect(validateFieldValues(f, [v]), show(v)).toBeDefined();
    });
  }

  it('covers every format and both kinds of pattern', () => {
    expect(Object.keys(fixture.formats).sort()).toEqual(['date', 'dn', 'email', 'number', 'phone', 'url']);
    expect(new Set(fixture.patterns.map((c) => c.browser))).toEqual(new Set(['checks', 'skips']));
  });
});

describe('trimming as Java does', () => {
  it('strips control characters and spaces from both ends of a date', () => {
    expect(validateFieldValues(field('date'), ['\u0001 2026-01-02 \u0000\t'])).toBeUndefined();
  });

  // CodeQL js/polynomial-redos: a trailing-whitespace pattern was retried at every position, so a
  // long run of them between two other characters took quadratic time.
  it('takes linear time on a long run of spaces inside a value', () => {
    const value = 'x' + ' '.repeat(60_000) + 'x';
    const started = performance.now();
    expect(validateFieldValues(field('date'), [value])).toBeDefined();
    expect(performance.now() - started).toBeLessThan(250);
  });
});

describe('the form editor', () => {
  const form = (pattern: string): FormDefinition =>
    ({ name: 'F', objectClasses: ['person'], rdnAttribute: 'cn', fields: [{ ...field(undefined, pattern), attribute: 'cn' }] }) as FormDefinition;

  it('warns, without refusing the form, when a pattern is checked only on save', () => {
    const lint = lintForm(form('(?i)abc'));
    expect(lint.errors.filter((e) => e.includes('pattern'))).toEqual([]);
    expect(lint.warnings).toContainEqual(expect.stringContaining('checked when the entry is saved'));
  });

  it('says nothing about a pattern the browser checks too', () => {
    const lint = lintForm(form('\\p{L}+'));
    expect([...lint.errors, ...lint.warnings].filter((m) => m.includes('pattern'))).toEqual([]);
  });
});
