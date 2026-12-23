import { describe, expect, it } from 'vitest';
import raw from '../../../shared/fixtures/validation-parity.json?raw';
import { browserPattern, browserPatternLimit, lintForm, MAX_PATTERN_INPUT, normalizeValues, validateFieldValues, type FormDefinition, type FormField, type TextFormat } from '@dsp/shared';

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
  /** Patterns neither side runs. */
  refused: { pattern: string; why: string }[];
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

  for (const c of fixture.refused) {
    it(`pattern ${c.pattern} is left alone (${c.why})`, () => {
      expect(browserPattern(c.pattern)).toBeNull();
      expect(validateFieldValues(field(undefined, c.pattern), ['anything'])).toBeUndefined();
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
    // Linear work is a few milliseconds and the quadratic pattern took seconds: a second leaves
    // room for a worker that shares its cores with others.
    expect(performance.now() - started).toBeLessThan(1000);
  });
});

/*
 * P2-FEC-03: the browser ran a field's pattern on the page's own thread with no limit, so a value
 * that did not match a pattern such as ([A-Za-z]+ ?)+ froze the tab on Save (2.5 s at 29
 * characters, four times that for every two more). P2-FEC-02: values were de-duplicated by
 * searching the list for each one, twice per field on every render of a form.
 */
describe('checks that cannot run away', () => {
  it('a pattern that backtracks without bound is left to the server, whatever the value', () => {
    for (const p of ['([A-Za-z]+ ?)+', '(\\w+\\s?)+', '(a+)+', '(a|aa)+', '(x+x+)+y', '([a-z]+)*']) {
      expect(browserPattern(p), p).toBeNull();
      const start = performance.now();
      expect(validateFieldValues(field(undefined, p), ['a'.repeat(59) + '1']), p).toBeUndefined();
      expect(performance.now() - start, p).toBeLessThan(50);
    }
  });

  /*
   * Found in review: a pattern with several open counts in a row has no nested count, yet a value
   * that does not match it took seconds to minutes (every split of the value between the counts is
   * tried). The browser now runs a pattern only on values short enough to try every way in a
   * bounded number of steps.
   */
  it('a pattern with several open counts is run only on values short enough to stay fast', () => {
    const slow: [string, (n: number) => string][] = [
      ['^(.*),(.*),(.*),(.*);$', (n) => ','.repeat(n)],
      ['\\d*\\d*\\d*\\d*\\d*\\d*x', (n) => '1'.repeat(n)],
      ['^\\w+\\s*\\w+\\s*\\w+\\s*\\w+$', (n) => 'a'.repeat(n - 1) + '!'],
      ['^[A-Za-z]+,? ?[A-Za-z]* ?[A-Za-z]*$', (n) => 'a'.repeat(n - 1) + '1'],
      ['a?'.repeat(25) + 'b', (n) => 'a'.repeat(Math.min(n, 50))],
      ['(x|xx)?'.repeat(16) + 'y', (n) => 'x'.repeat(Math.min(n, 40))],
      ['a*a*b', (n) => 'a'.repeat(n)],
      ['a*a*a*b', (n) => 'a'.repeat(n)],
      ['.*.*.*x', (n) => 'a'.repeat(n)],
      ['(a+){3}b', (n) => 'a'.repeat(n)],
    ];
    for (const [p, worst] of slow) {
      const limit = browserPatternLimit(p);
      expect(limit, p).toBeLessThan(MAX_PATTERN_INPUT);
      const f = field(undefined, p);
      const start = performance.now();
      // Values of 400 and of 4,096 characters took from 11 seconds to over a minute.
      for (const n of [400, MAX_PATTERN_INPUT]) if (n > limit) expect(validateFieldValues(f, [worst(n)]), p).toBeUndefined();
      if (limit > 0) expect(validateFieldValues(f, [worst(limit)]), p).toMatch(/does not match/);
      expect(performance.now() - start, p).toBeLessThan(1_000);
    }
    expect(browserPatternLimit('\\d*\\d*\\d*\\d*\\d*\\d*x')).toBe(0);
    expect(browserPattern('\\d*\\d*\\d*\\d*\\d*\\d*x')).toBeNull();
    // A choice repeated a bounded number of times is run while its ways stay within the steps allowed, and not beyond.
    const start = performance.now();
    expect(validateFieldValues(field(undefined, '(?:a|aa){1,20}c'), ['a'.repeat(40)])).toMatch(/does not match/);
    expect(performance.now() - start).toBeLessThan(1_000);
    expect(browserPattern('(?:a|aa){1,40}c')).toBeNull();
  });

  it('ordinary patterns are still checked on every value the server checks', () => {
    for (const p of ['[A-Za-z]+', '\\p{L}+', '\\d{3}-\\d{4}', '^(0|[1-9]\\d*)$', '(\\+\\d{1,3} )?\\d{3,14}', '(?=.*\\d)(?=.*[a-z])(?=.*[A-Z]).{8,}',
      '^\\d{1,3}(\\.\\d{1,3}){3}$', '^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$', '(ab)+']) {
      expect(browserPatternLimit(p), p).toBe(MAX_PATTERN_INPUT);
    }
    // Two open counts: most of that length. Three: a few hundred characters.
    expect(browserPatternLimit('[A-Z][a-z]+( [A-Z][a-z]+)?')).toBeGreaterThan(2_000);
    expect(browserPatternLimit('[a-z]+@[a-z]+\\.[a-z]+')).toBeGreaterThan(150);
    const f = field(undefined, '[a-z]+@[a-z]+\\.[a-z]+');
    const limit = browserPatternLimit('[a-z]+@[a-z]+\\.[a-z]+');
    expect(validateFieldValues(f, ['a'.repeat(limit - 4) + '@b.c'])).toBeUndefined();
    expect(validateFieldValues(f, ['a'.repeat(limit - 3) + '@b1'])).toMatch(/does not match/);
    expect(validateFieldValues(f, ['a'.repeat(limit) + '@b1']), 'longer than the browser checks: the server says').toBeUndefined();
  });

  it('a value longer than the server matches is left to the server', () => {
    const f = field(undefined, '[a-z]+');
    expect(validateFieldValues(f, ['a'.repeat(MAX_PATTERN_INPUT) + '1'])).toBeUndefined();
    expect(validateFieldValues(f, ['a'.repeat(MAX_PATTERN_INPUT - 1) + '1'])).toMatch(/does not match/);
    expect(validateFieldValues(f, ['a'.repeat(MAX_PATTERN_INPUT)])).toBeUndefined();
  });

  it('a form that holds such a pattern says where it is checked', () => {
    const form: FormDefinition = {
      id: 'f', name: 'F', objectClasses: ['person'], rdnAttribute: 'cn', fields: [{ ...field(undefined, '([A-Za-z]+ ?)+'), attribute: 'cn', required: true }],
    } as unknown as FormDefinition;
    expect(lintForm(form).warnings.join(' ')).toMatch(/checked when the entry is saved/);
  });

  it('fifty thousand values are made a list without duplicates at once', () => {
    const dns = Array.from({ length: 50_000 }, (_, i) => `uid=user${i},ou=people,dc=example,dc=com`);
    normalizeValues(dns.slice(0, 100));
    const start = performance.now();
    const out = normalizeValues([...dns, ...dns.slice(0, 1000), ' uid=user7,ou=people,dc=example,dc=com ', '', null]);
    expect(performance.now() - start).toBeLessThan(100);
    expect(out).toEqual(dns);
  });
});

/*
 * The e-mail and phone formats are scans, not the expressions below, which took time quadratic in
 * the length of a long value they refused. The scans accept exactly what the expressions accepted
 * (FormatChecksTest checks the server's the same way).
 */
describe('e-mail and phone checks', () => {
  const EMAIL = /^[^\t\n\v\f\r @]+@[^\t\n\v\f\r @]+\.[^\t\n\v\f\r @]+$/;
  const PHONE = /^\+?[0-9 ()./-]{3,}([\t\n\v\f\r ]*(x|ext\.?)[\t\n\v\f\r ]*\d+)?$/i;
  const accepted = (format: TextFormat, v: string) => validateFieldValues(field(format), [v]) === undefined;

  // A seeded generator, so a failure can be reproduced.
  let seed = 20261213;
  const next = (n: number) => {
    seed = (Math.imul(seed, 1103515245) + 12345) >>> 0;
    return (seed >>> 8) % n;
  };
  const chars = (from: string, max: number) => Array.from({ length: next(max + 1) }, () => from[next(from.length)]).join('');
  const ALPHABET = '0123456789 ()./-+@.xXeEtTa\t\n\v\f\r  \u0085ſ';
  const PIECES = ['a', 'b', '@', '.', '1', '23', '456', ' ', '  ', '+', '(', ')', '-', '/', 'x', 'X', 'ext', 'EXT.', 'Ext', '\t', '\n', '\v', ' ', 'e', 't'];
  const EXTENSIONS = ['x', 'X', 'ext', 'EXT.', 'Ext', 'ex', 'ext..'];
  const SPACES = ' \t\n\v\f\r';
  const random = (): string => {
    let v: string;
    switch (next(4)) {
      case 0:
        v = chars(ALPHABET, 12);
        break;
      case 1:
        v = Array.from({ length: next(7) }, () => PIECES[next(PIECES.length)]).join('');
        break;
      case 2:
        v = `${chars('ab.', 3)}@${chars('ab.', 3)}.${chars('ab.', 3)}`;
        break;
      default:
        v = (next(2) ? '+' : '') + chars('0123456789 ()./-', 6);
        if (next(2)) v += chars(SPACES, 2) + EXTENSIONS[next(EXTENSIONS.length)] + chars(SPACES, 2) + chars('0123456789', 3);
    }
    if (v.length > 0 && next(3) === 0) {
      const i = next(v.length);
      v = v.slice(0, i) + ALPHABET[next(ALPHABET.length)] + v.slice(i + 1);
    }
    return v;
  };

  it('accept exactly what the expressions accepted', () => {
    const differ: string[] = [];
    let emails = 0;
    let phones = 0;
    for (let i = 0; i < 100_000; i++) {
      const v = random();
      const email = EMAIL.test(v);
      const phone = PHONE.test(v);
      if (accepted('email', v) !== email) differ.push(`email ${show(v)} -> ${!email}`);
      if (accepted('phone', v) !== phone) differ.push(`phone ${show(v)} -> ${!phone}`);
      if (email) emails++;
      if (phone) phones++;
    }
    expect(differ.slice(0, 20)).toEqual([]);
    expect(emails).toBeGreaterThan(500);
    expect(phones).toBeGreaterThan(500);
  });

  it('take linear time on a long value', () => {
    const spaces = ' '.repeat(50_000);
    const started = performance.now();
    expect(accepted('email', 'a@' + '.'.repeat(50_000) + '@')).toBe(false);
    expect(accepted('phone', '1' + spaces + '!')).toBe(false);
    expect(accepted('phone', '1' + spaces + 'x!')).toBe(false);
    // The patterns these checks replaced took 4.4 s on these values: a second separates the two
    // on a busy worker as well.
    expect(performance.now() - started).toBeLessThan(1000);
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

  it('says up to which length a pattern with several open counts is checked as it is typed', () => {
    const limit = browserPatternLimit('[a-z]+@[a-z]+\\.[a-z]+');
    expect(limit).toBeLessThan(256);
    expect(lintForm(form('[a-z]+@[a-z]+\\.[a-z]+')).warnings).toContainEqual(expect.stringContaining(`values of up to ${limit} characters`));
    expect(lintForm(form('[a-z]+@[a-z]+')).warnings.filter((m) => m.includes('pattern'))).toEqual([]);
  });
});
