import type { EntryAttributes, FormDefinition, FormField, OptionItem } from './types';
import { isValidDn } from './dn';

export type ValidationMode = 'create' | 'update' | 'self';

export interface ValidationOptions {
  mode: ValidationMode;
  /**
   * Allowed option values for LDAP-backed drop downs keyed by field id.
   * When omitted, LDAP-backed option membership is not checked.
   */
  resolvedOptions?: Record<string, OptionItem[]>;
}

export interface ValidationResult {
  /** Values to write, keyed by lower-cased attribute name. Only writable fields are present. */
  values: EntryAttributes;
  errors: Record<string, string>;
}

// As FormValidator.java checks numbers (FE-04).
const NUMBER = /^-?\d+(\.\d+)?$/;

/*
 * The e-mail and phone formats are scans that accept exactly what these expressions accept:
 *   e-mail  /^[^\t\n\v\f\r @]+@[^\t\n\v\f\r @]+\.[^\t\n\v\f\r @]+$/
 *   phone   /^\+?[0-9 ()./-]{3,}([\t\n\v\f\r ]*(x|ext\.?)[\t\n\v\f\r ]*\d+)?$/i
 * The expressions took time quadratic in the length of a value they refused: every split of a long
 * run between two of their parts was tried. FormValidator.java has the same scans.
 */

/** Java's \s: the six ASCII whitespace characters. */
const isSpace = (c: string | undefined) => c === ' ' || c === '\t' || c === '\n' || c === '\v' || c === '\f' || c === '\r';

/** No whitespace, one "@" with something before it, and a "." inside the domain (not its first or last character). */
function isEmail(v: string): boolean {
  let at = -1;
  for (let i = 0; i < v.length; i++) {
    const c = v[i];
    if (isSpace(c)) return false;
    if (c === '@') {
      if (at >= 0) return false;
      at = i;
    }
  }
  if (at < 1) return false;
  for (let i = at + 2; i < v.length - 1; i++) {
    if (v[i] === '.') return true;
  }
  return false;
}

const isPhoneChar = (c: string) => (c >= '0' && c <= '9') || c === ' ' || c === '(' || c === ')' || c === '.' || c === '/' || c === '-';
const isDigit = (c: string) => c >= '0' && c <= '9';
/** The ASCII letter `lower` in either case (the expression was case-insensitive). */
const isLetter = (c: string | undefined, lower: string) => c === lower || c === lower.toUpperCase();

/**
 * An optional "+", at least three of 0-9, space, ( ) . / -, then optionally whitespace, "x", "ext"
 * or "ext.", whitespace and digits. The number takes every such character it can: spaces it takes
 * would otherwise have been the extension's leading whitespace, which may be empty.
 */
function isPhone(v: string): boolean {
  let i = v.startsWith('+') ? 1 : 0;
  const start = i;
  while (i < v.length && isPhoneChar(v[i])) i++;
  if (i - start < 3) return false;
  if (i === v.length) return true;
  while (isSpace(v[i])) i++;
  if (isLetter(v[i], 'x')) {
    i++;
  } else if (isLetter(v[i], 'e') && isLetter(v[i + 1], 'x') && isLetter(v[i + 2], 't')) {
    i += 3;
    if (v[i] === '.') i++;
  } else {
    return false;
  }
  while (isSpace(v[i])) i++;
  const digits = i;
  while (i < v.length && isDigit(v[i])) i++;
  return i > digits && i === v.length;
}

/*
 * A field's pattern is written for the server, which runs it with Java's regular expressions. The
 * browser checks it as it is typed only when it can read it the way Java does; otherwise only the
 * server checks it, when the entry is saved, so the browser never refuses a value the server would
 * take (FE-04). shared/fixtures/validation-parity.json holds the cases both sides are tested on.
 */

/** General categories, written the same way in Java and JavaScript (\p{L}, \p{Lu}, ...). */
const CATEGORIES = new Set(
  'L Lu Ll Lt Lm Lo M Mn Mc Me N Nd Nl No P Pc Pd Ps Pe Pi Pf Po S Sm Sc Sk So Z Zs Zl Zp C Cc Cf Cs Co Cn ASCII'.split(' '),
);
/** Characters that keep their backslash in JavaScript's u mode; any other escaped symbol is written bare. */
const SYNTAX = '^$\\.*+?()[]{}|/';
const JAVA_SPACE = '\\t\\n\\v\\f\\r ';
/** Java's \v: vertical whitespace. */
const JAVA_VERTICAL = '\\n\\v\\f\\r\\x85\\u2028\\u2029';
/** Java's line terminators, which its "." does not match and its "$" may stand before. */
const JAVA_LINE_END = '\\n\\r\\x85\\u2028\\u2029';

class NotPortable extends Error {}

const codeEscape = (cp: number) => `\\u{${cp.toString(16)}}`;

/**
 * Translates a Java pattern to a JavaScript (u mode) pattern that matches the same strings, or
 * throws NotPortable. Constructs JavaScript has no equivalent for, or that it reads differently,
 * are not portable: flags such as (?i), possessive quantifiers, atomic groups, back-references
 * (an unset group matches nothing in Java but the empty string in JavaScript), class
 * intersections and nested classes, \Q...\E, Java's POSIX and script properties.
 */
function translate(p: string): string {
  let out = '';
  let i = 0;
  const n = p.length;

  /** The escape at `i` (a backslash), translated; `inClass` when inside [...]. */
  const escape = (inClass: boolean): string => {
    const c = p[i + 1];
    if (c === undefined) throw new NotPortable();
    i += 2;
    switch (c) {
      case 'd': case 'D': case 'w': case 'W': case 't': case 'n': case 'f': case 'r':
        return '\\' + c;
      case 'b': case 'B':
        if (inClass) throw new NotPortable();
        return '\\' + c;
      case 's':
        return inClass ? JAVA_SPACE : `[${JAVA_SPACE}]`;
      case 'S':
        if (inClass) throw new NotPortable();
        return `[^${JAVA_SPACE}]`;
      case 'v':
        return inClass ? JAVA_VERTICAL : `[${JAVA_VERTICAL}]`;
      case 'a':
        return '\\x07';
      case 'e':
        return '\\x1b';
      case 'x': {
        const two = /^[0-9a-fA-F]{2}/.exec(p.slice(i));
        if (two) {
          i += 2;
          return '\\x' + two[0];
        }
        const braced = /^\{([0-9a-fA-F]{1,6})\}/.exec(p.slice(i));
        if (!braced || parseInt(braced[1], 16) > 0x10ffff) throw new NotPortable();
        i += braced[0].length;
        return codeEscape(parseInt(braced[1], 16));
      }
      case 'u': {
        const four = /^[0-9a-fA-F]{4}/.exec(p.slice(i));
        if (!four) throw new NotPortable();
        i += 4;
        return '\\u' + four[0];
      }
      case '0': {
        // Octal: \0n, \0nn, or \0mnn with m at most 3.
        const oct = /^(?:[0-3][0-7]{2}|[0-7]{1,2})/.exec(p.slice(i));
        if (!oct) throw new NotPortable();
        i += oct[0].length;
        return codeEscape(parseInt(oct[0], 8));
      }
      case 'c': {
        const x = p.codePointAt(i);
        if (x === undefined) throw new NotPortable();
        i += x > 0xffff ? 2 : 1;
        return codeEscape(x ^ 64);
      }
      case 'p': case 'P': {
        let name: string;
        if (p[i] === '{') {
          const end = p.indexOf('}', i);
          if (end < 0) throw new NotPortable();
          name = p.slice(i + 1, end);
          i = end + 1;
        } else {
          name = p[i] ?? '';
          i += 1;
        }
        if (!CATEGORIES.has(name)) throw new NotPortable();
        return `\\${c}{${name}}`;
      }
      default:
        break;
    }
    if (/[A-Za-z0-9]/.test(c)) throw new NotPortable(); // \Q \E \A \z \Z \G \R \X \N \h \k \1 ...
    if (SYNTAX.includes(c) || (inClass && c === '-')) return '\\' + c;
    // Any other escaped character stands for itself; a character outside the BMP takes two units.
    const cp = p.codePointAt(i - 1)!;
    if (cp > 0xffff) i += 1;
    return String.fromCodePoint(cp);
  };

  /** After a quantifier: a lazy "?" is kept; a possessive "+" is not portable. */
  const quantifierSuffix = () => {
    if (p[i] === '?') {
      i++;
      return '?';
    }
    if (p[i] === '+') throw new NotPortable();
    return '';
  };

  while (i < n) {
    const c = p[i];
    if (c === '\\') {
      out += escape(false);
    } else if (c === '[') {
      out += '[';
      i++;
      if (p[i] === '^') {
        out += '^';
        i++;
      }
      if (p[i] === ']') throw new NotPortable(); // Java: a literal "]"; JavaScript: an empty class
      for (;;) {
        if (i >= n) throw new NotPortable();
        const d = p[i];
        if (d === ']') {
          out += ']';
          i++;
          break;
        }
        if (d === '[' || (d === '&' && p[i + 1] === '&')) throw new NotPortable();
        if (d === '\\') {
          // A shorthand that stands for several characters (\s, \v: written out; \d, \w, \p{..}).
          const set = 'svdDwWpP'.includes(p[i + 1] ?? '');
          out += escape(true);
          // In Java a hyphen right after one is a hyphen (P2-FEC-04). Written bare, it made a range
          // from the last character \s or \v was written out to (a space) to whatever followed, so
          // [A-Za-z\s-']+ refused "Mary-Jane"; after \d, \w or \p{..} u mode refuses the class.
          if (set && p[i] === '-') {
            out += '\\-';
            i++;
          }
        } else {
          out += d;
          i++;
        }
      }
    } else if (c === '(') {
      i++;
      if (p[i] !== '?') {
        out += '(';
      } else {
        const m = /^\?(?::|=|!|<=|<!|<[A-Za-z][A-Za-z0-9]*>)/.exec(p.slice(i));
        if (!m) throw new NotPortable(); // (?> (?i) (?i: ...
        out += '(' + m[0];
        i += m[0].length;
      }
    } else if (c === '*' || c === '+' || c === '?') {
      out += c;
      i++;
      out += quantifierSuffix();
    } else if (c === '{') {
      const m = /^\{\d+(?:,\d*)?\}/.exec(p.slice(i));
      if (!m) throw new NotPortable();
      out += m[0];
      i += m[0].length;
      out += quantifierSuffix();
    } else if (c === '}' || c === ']') {
      out += '\\' + c; // literal in Java, an error in u mode
      i++;
    } else if (c === '.') {
      out += `[^${JAVA_LINE_END}]`;
      i++;
    } else if (c === '$') {
      // Java's "$": at the end, or before a line terminator that ends the input.
      out += `(?=(?:\\r\\n|[${JAVA_LINE_END}])?$)`;
      i++;
    } else {
      out += c;
      i++;
    }
  }
  return out;
}

/** The shape of a translated pattern, as far as the refusals below need it. */
type Shape =
  | { t: 'char' } // reads one character
  | { t: 'anchor' } // reads nothing: ^, $, \b, \B
  | { t: 'seq'; items: Shape[] }
  | { t: 'alt'; branches: Shape[] }
  | { t: 'group'; look: '' | 'ahead' | 'behind'; body: Shape }
  | { t: 'rep'; min: number; max: number; atom: Shape };

/** As the server's RegexCheck: the largest count, ways of matching nothing, and lookbehind lengths. */
const MAX_REPEAT = 1000;
const MAX_EMPTY_CHOICES = 16;
const MAX_LOOKBEHIND_WINDOW = 32;
const MAX_LOOKBEHIND_TOTAL = 64;
/** The longest value the server matches against a pattern (SafeRegex.MAX_INPUT_LENGTH). */
export const MAX_PATTERN_INPUT = 4096;
/**
 * The steps a pattern may take on one value here. The server stops a pattern after 50 ms; a
 * browser cannot stop one, so it runs a pattern only on values short enough that every way of
 * matching them can be tried within this many steps (some tens of milliseconds).
 */
const MAX_STEPS = 1e7;
/** A pattern that stays within MAX_STEPS only on values shorter than this is left to the server. */
const MIN_CHECKED_INPUT = 32;

/** Reads the shape of a pattern `translate` wrote (so: JavaScript's syntax, classes not nested). */
function shapeOf(s: string): Shape {
  let i = 0;
  const count = /\{(\d+)(?:(,)(\d*))?\}/y;
  const atom = (): Shape => {
    const c = s[i];
    if (c === '(') {
      i++;
      let look: '' | 'ahead' | 'behind' = '';
      if (s[i] === '?') {
        if (s[i + 1] === ':') i += 2;
        else if (s[i + 1] === '=' || s[i + 1] === '!') {
          look = 'ahead';
          i += 2;
        } else if (s[i + 1] === '<' && (s[i + 2] === '=' || s[i + 2] === '!')) {
          look = 'behind';
          i += 3;
        } else {
          i = s.indexOf('>', i) + 1; // a named group
          if (i === 0) throw new NotPortable();
        }
      }
      const body = alternation();
      if (s[i] !== ')') throw new NotPortable();
      i++;
      return { t: 'group', look, body };
    }
    if (c === '[') {
      i++;
      while (i < s.length && s[i] !== ']') i += s[i] === '\\' ? 2 : 1;
      if (i >= s.length) throw new NotPortable();
      i++;
      return { t: 'char' };
    }
    if (c === '\\') {
      const e = s[i + 1];
      if (e === 'b' || e === 'B') {
        i += 2;
        return { t: 'anchor' };
      }
      if ((e === 'u' && s[i + 2] === '{') || e === 'p' || e === 'P') {
        i = s.indexOf('}', i) + 1;
        if (i === 0) throw new NotPortable();
      } else {
        i += e === 'u' ? 6 : e === 'x' ? 4 : e === 'c' ? 3 : 2;
      }
      return { t: 'char' };
    }
    i++;
    return c === '^' || c === '$' ? { t: 'anchor' } : { t: 'char' };
  };
  const sequence = (): Shape => {
    const items: Shape[] = [];
    while (i < s.length && s[i] !== '|' && s[i] !== ')') {
      let a = atom();
      for (;;) {
        const c = s[i];
        let min: number;
        let max: number;
        if (c === '*' || c === '+' || c === '?') {
          min = c === '+' ? 1 : 0;
          max = c === '?' ? 1 : Infinity;
          i++;
        } else {
          count.lastIndex = i;
          const m = c === '{' ? count.exec(s) : null;
          if (!m) break;
          min = Number(m[1]);
          max = m[2] === undefined ? min : m[3] === '' ? Infinity : Number(m[3]);
          i += m[0].length;
        }
        if (s[i] === '?') i++; // lazy
        a = { t: 'rep', min, max, atom: a };
      }
      items.push(a);
    }
    return items.length === 1 ? items[0] : { t: 'seq', items };
  };
  const alternation = (): Shape => {
    const branches = [sequence()];
    while (s[i] === '|') {
      i++;
      branches.push(sequence());
    }
    return branches.length === 1 ? branches[0] : { t: 'alt', branches };
  };
  const root = alternation();
  if (i < s.length) throw new NotPortable();
  return root;
}

/** Whether the shape can match without reading a character. */
function nullable(n: Shape): boolean {
  switch (n.t) {
    case 'char':
      return false;
    case 'anchor':
      return true;
    case 'seq':
      return n.items.every(nullable);
    case 'alt':
      return n.branches.some(nullable);
    case 'group':
      return n.look !== '' || nullable(n.body);
    case 'rep':
      return n.min === 0 || nullable(n.atom);
  }
}

/** The shortest and the longest text the shape reads. */
function width(n: Shape): [number, number] {
  switch (n.t) {
    case 'char':
      return [1, 1];
    case 'anchor':
      return [0, 0];
    case 'seq':
      return n.items.map(width).reduce<[number, number]>((a, w) => [a[0] + w[0], a[1] + w[1]], [0, 0]);
    case 'alt': {
      const all = n.branches.map(width);
      return [Math.min(...all.map((w) => w[0])), Math.max(...all.map((w) => w[1]))];
    }
    case 'group':
      return n.look !== '' ? [0, 0] : width(n.body);
    case 'rep': {
      const w = width(n.atom);
      return [w[0] * n.min, w[1] === 0 ? 0 : w[1] * n.max];
    }
  }
}

/** An upper bound on the ways of matching nothing (the server's RegexCheck.emptyChoices). */
function emptyChoices(n: Shape): number {
  const product = (nodes: Shape[]) => nodes.reduce((p, x) => Math.min(p * emptyChoices(x), 1e9), 1);
  switch (n.t) {
    case 'seq':
      return product(n.items);
    case 'alt':
      return Math.min(Math.max(1, n.branches.filter(nullable).length) * product(n.branches), 1e9);
    case 'group':
      return emptyChoices(n.body);
    case 'rep':
      return Math.min((n.min === 0 && nullable(n.atom) ? 2 : 1) * emptyChoices(n.atom), 1e9);
    default:
      return 1;
  }
}

/**
 * An upper bound on the steps a backtracking matcher takes to try every way of matching the shape
 * at one place in a text of `len` characters, and on the number of those ways: `[steps, ways]`.
 * After each way a part can match, everything that follows is tried again, so in a sequence the
 * steps of what follows are multiplied by the ways of what precedes. It knows nothing about which
 * characters the parts read: two counts over classes that cannot overlap are bounded as if they
 * could.
 */
function steps(n: Shape, len: number): [number, number] {
  const cap = (x: number) => Math.min(x, 1e18);
  switch (n.t) {
    case 'char':
    case 'anchor':
      return [1, 1];
    case 'seq': {
      let t = 0;
      let w = 1;
      for (let i = n.items.length - 1; i >= 0; i--) {
        const [ti, wi] = steps(n.items[i], len);
        t = cap(ti + wi * t);
        w = cap(wi * w);
      }
      return [Math.max(t, 1), w];
    }
    case 'alt': {
      let t = 0;
      let w = 0;
      for (const b of n.branches) {
        const [tb, wb] = steps(b, len);
        t = cap(t + tb);
        w = cap(w + wb);
      }
      return [Math.max(t, 1), Math.max(w, 1)];
    }
    case 'group': {
      const [t, w] = steps(n.body, len);
      return n.look === '' ? [t, w] : [t, 1]; // once a lookaround has matched it is not gone back into
    }
    case 'rep': {
      const [ta, wa] = steps(n.atom, len);
      const each = width(n.atom)[0];
      // The rounds the text has room for (a round that reads nothing ends the repeat).
      const room = each > 0 ? Math.floor(len / each) : len + 1;
      const most = Math.min(n.max, room);
      const tried = Math.max(1, Math.min(n.max, room + 1));
      if (wa <= 1) return [cap(ta * tried), Math.max(1, most - n.min + 1)];
      // Each round can go several ways: wa^k ways of doing k rounds.
      let t = 0;
      let w = 0;
      let power = 1; // wa^k
      for (let k = 0; k <= most && power < 1e18; k++) {
        if (k < tried) t = cap(t + ta * power);
        if (k >= n.min) w = cap(w + power);
        power = cap(power * wa);
      }
      if (power >= 1e18) return [1e18, 1e18];
      return [Math.max(t, 1), Math.max(w, 1)];
    }
  }
}

/**
 * The longest value the browser may run the pattern on, or NotPortable when it should not run it
 * at all (the server then checks the value when the entry is saved). The server runs a pattern
 * with a time budget and an input limit; here it runs on the page's own thread and cannot be
 * stopped, and a value that does not match a pattern such as `([A-Za-z]+ ?)+` froze the tab on
 * Save, the time doubling with every character or two (P2-FEC-03). So:
 *
 * - a pattern is run only on values short enough that every way of matching them can be tried in
 *   {@link MAX_STEPS} steps ({@link steps}): `[a-z]+` on any value, `\w+@\w+\.\w+` on some 170
 *   characters, and `(a+)+`, `(\w+\s?)+` or `\d*\d*\d*\d*\d*x` on none;
 * - refused outright: a part repeated more than once that can match nothing, and what the server's
 *   RegexCheck refuses for every pattern: a count above 1000, too many ways of matching nothing,
 *   and a lookbehind that is inside another lookaround, has no longest length or too many lengths
 *   to try.
 *
 * The bound does not know which characters a part reads, so some harmless patterns are left to the
 * server with the others (`[a-z0-9]+(-[a-z0-9]+)*`); their check only moves there.
 */
function checkedInput(translated: string): number {
  const root = shapeOf(translated);
  let starts = 0;
  const check = (n: Shape, insideLook: boolean): void => {
    switch (n.t) {
      case 'seq':
        n.items.forEach((x) => check(x, insideLook));
        break;
      case 'alt':
        n.branches.forEach((x) => check(x, insideLook));
        break;
      case 'rep':
        if (n.min > MAX_REPEAT || (n.max !== Infinity && n.max > MAX_REPEAT)) throw new NotPortable();
        if (n.max > 1 && nullable(n.atom)) throw new NotPortable();
        check(n.atom, insideLook);
        break;
      case 'group':
        if (n.look === 'behind') {
          if (insideLook) throw new NotPortable();
          const [min, max] = width(n.body);
          if (max === Infinity || max - min + 1 > MAX_LOOKBEHIND_WINDOW) throw new NotPortable();
          starts += max - min + 1;
          if (starts > MAX_LOOKBEHIND_TOTAL) throw new NotPortable();
        }
        check(n.body, insideLook || n.look !== '');
        break;
      default:
        break;
    }
  };
  check(root, false);
  if (emptyChoices(root) > MAX_EMPTY_CHOICES) throw new NotPortable();
  const within = (len: number) => steps(root, len)[0] <= MAX_STEPS;
  let longest = MAX_PATTERN_INPUT;
  if (!within(longest)) {
    // More steps on a longer value, never fewer: the longest value that stays within them.
    let low = 0;
    let high = MAX_PATTERN_INPUT;
    while (high - low > 1) {
      const mid = (low + high) >> 1;
      if (within(mid)) low = mid;
      else high = mid;
    }
    longest = within(low) ? low : 0;
  }
  if (longest < MIN_CHECKED_INPUT) throw new NotPortable();
  return longest;
}

const BROWSER_PATTERNS = new Map<string, { re: RegExp; longest: number } | null>();

function browserCheck(pattern: string): { re: RegExp; longest: number } | null {
  if (BROWSER_PATTERNS.has(pattern)) return BROWSER_PATTERNS.get(pattern)!;
  let check: { re: RegExp; longest: number } | null;
  try {
    const translated = translate(pattern);
    check = { re: new RegExp(`^(?:${translated})$`, 'u'), longest: checkedInput(translated) };
  } catch {
    check = null;
  }
  if (BROWSER_PATTERNS.size >= 256) BROWSER_PATTERNS.clear();
  BROWSER_PATTERNS.set(pattern, check);
  return check;
}

/**
 * The browser's version of a field pattern (anchored, as the server anchors it), or null when the
 * browser cannot check it the way the server does; such a pattern is checked only on save.
 */
export function browserPattern(pattern: string): RegExp | null {
  return browserCheck(pattern)?.re ?? null;
}

/**
 * The longest value the browser checks against the pattern (0 when it does not check it at all):
 * {@link MAX_PATTERN_INPUT} for most patterns, less for one with several open counts, which could
 * take long on a longer value. A longer value is checked when the entry is saved.
 */
export function browserPatternLimit(pattern: string): number {
  return browserCheck(pattern)?.longest ?? 0;
}

/**
 * Java's String.trim: strips characters up to U+0020 from both ends. A scan, not a pattern: a
 * trailing `[\u0000- ]+$` is tried again at each character of a long inner run, which takes time
 * quadratic in its length (CodeQL js/polynomial-redos).
 */
function javaTrim(s: string): string {
  let start = 0;
  let end = s.length;
  while (start < end && s.charCodeAt(start) <= 0x20) start++;
  while (end > start && s.charCodeAt(end - 1) <= 0x20) end--;
  return s.slice(start, end);
}

const isOther = (c: string) => {
  const code = c.charCodeAt(0);
  return code >= 0x80 && !(code <= 0x9f) && !/[\p{Zs}\p{Zl}\p{Zp}]/u.test(c);
};
const UNRESERVED = /[A-Za-z0-9\-_.!~*'()]/;

/**
 * Whether each character of `s` is allowed: a letter, digit or one of "-_.!~*'()", one of
 * `extra`, an escape "%" and two hex digits, or a non-ASCII character that is not a space or a
 * control character (java.net.URI's rules).
 */
function uriChars(s: string, extra: string): boolean {
  for (let k = 0; k < s.length; k++) {
    const c = s[k];
    if (c === '%') {
      if (!/^[0-9a-fA-F]{2}$/.test(s.slice(k + 1, k + 3))) return false;
      k += 2;
    } else if (!(UNRESERVED.test(c) || extra.includes(c) || isOther(c))) {
      return false;
    }
  }
  return true;
}

const URIC = ';/?:@&=+$,[]';
const PATH = ';/:@&=+$,';
const REG_NAME = '$,;:@&=+';

/** Whether java.net.URI reads `v` as an absolute URI (FormValidator.isUrl). */
export function isUrl(v: string): boolean {
  const m = /^([A-Za-z][A-Za-z0-9+.-]*):([\s\S]*)$/.exec(v);
  if (!m) return false;
  let rest = m[2];
  const hash = rest.indexOf('#');
  if (hash >= 0) {
    const fragment = rest.slice(hash + 1);
    if (fragment.includes('#') || !uriChars(fragment, URIC)) return false;
  }
  const whole = rest;
  rest = hash >= 0 ? rest.slice(0, hash) : rest;
  if (!rest.startsWith('/')) return rest !== '' && uriChars(rest, URIC); // opaque: mailto:, urn:, http:x
  let path = rest;
  if (rest.startsWith('//')) {
    const end = rest.slice(2).search(/[/?]/);
    const authority = end < 0 ? rest.slice(2) : rest.slice(2, 2 + end);
    if (authority === '' && whole.length === 2) return false; // "http://": an authority is expected
    if (authority !== '' && !isAuthority(authority)) return false;
    path = end < 0 ? '' : rest.slice(2 + end);
  }
  const q = path.indexOf('?');
  if (q >= 0 && !uriChars(path.slice(q + 1), URIC)) return false;
  return uriChars(q >= 0 ? path.slice(0, q) : path, PATH);
}

/** A registry-based authority, or a server-based one with an IPv6 address in brackets. */
function isAuthority(a: string): boolean {
  if (uriChars(a, REG_NAME)) return true;
  const m = /^(?:([^@[\]]*)@)?\[([^\]]+)\](?::(\d*))?$/.exec(a);
  if (!m || (m[1] !== undefined && !uriChars(m[1], ';:&=+$,'))) return false;
  try {
    new URL(`http://[${m[2]}]/`);
    return true;
  } catch {
    return false;
  }
}

/**
 * The days of month `mo` of the year `y`. Not by Date.UTC, which reads the years 0 to 99 as 1900 to
 * 1999: 29 February of the year 0000, which the server takes, was refused here (P2-FEC-15).
 */
const daysIn = (y: number, mo: number) => {
  const d = new Date(0);
  d.setUTCFullYear(y, mo, 0);
  return d.getUTCDate();
};
const validDate = (y: number, mo: number, d: number) => mo >= 1 && mo <= 12 && d >= 1 && d <= daysIn(y, mo);

/** Whether the server reads `v` as a date (Dates.parse): yyyy-mm-dd, yyyymmdd[hh[mm[ss]]], or a generalized time. */
export function isDateValue(v: string): boolean {
  const s = javaTrim(v);
  let m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(s);
  if (s.length === 10 && s[4] === '-') return !!m && validDate(+m[1], +m[2], +m[3]);
  if (/^\d{8}(?:\d{2}(?:\d{2}(?:\d{2})?)?)?$/.test(s)) return validDate(+s.slice(0, 4), +s.slice(4, 6), +s.slice(6, 8));
  m = /^(\d{4})(\d{2})(\d{2})(\d{2})(?:(\d{2})(\d{2})?)?(?:\.\d+)?(?:Z|[+-](\d{2})(\d{2})?)$/.exec(s);
  if (!m) return false;
  const [, y, mo, d, h, mi = '0', sec = '0', oh = '0', om = '0'] = m;
  // An offset of nothing is written "Z", "+0000" or "-0000": the server refuses "+00" and "-00" (P2-FEC-15).
  if (m[7] === '00' && m[8] === undefined) return false;
  return +y >= 1 && validDate(+y, +mo, +d) && +h <= 23 && +mi <= 59 && +sec <= 59 && +oh <= 23 && +om <= 59;
}

export function normalizeValues(raw: unknown): string[] {
  if (raw === undefined || raw === null) return [];
  const list = Array.isArray(raw) ? raw : [raw];
  const out: string[] = [];
  const seen = new Set<string>();
  for (const v of list) {
    if (v === undefined || v === null) continue;
    const s = String(v).trim();
    // A set, not out.includes: that searched the list for every value, which took seconds for a
    // group's few thousand members and ran on every keystroke of its form (P2-FEC-02).
    if (s !== '' && !seen.has(s)) {
      seen.add(s);
      out.push(s);
    }
  }
  return out;
}

/** Whether a field can be written in the given mode. */
export function isFieldWritable(form: FormDefinition, field: FormField, mode: ValidationMode): boolean {
  const isRdn = field.attribute.toLowerCase() === form.rdnAttribute.toLowerCase();
  if (mode === 'create') return !field.readOnly || isRdn;
  if (field.readOnly) return false;
  if (mode === 'self') return field.selfEditable;
  return true;
}

export function staticOptions(field: FormField): OptionItem[] | undefined {
  return field.dropdown?.type === 'static' ? field.dropdown.options : undefined;
}

export function validateFieldValues(
  field: FormField,
  values: string[],
  resolvedOptions?: OptionItem[],
): string | undefined {
  if (field.required && values.length === 0) return `${field.label} is required`;
  if (!field.multiValued && values.length > 1) return `${field.label} accepts a single value`;

  for (const v of values) {
    if (field.maxLength && v.length > field.maxLength) {
      return `${field.label} must be at most ${field.maxLength} characters`;
    }
    if (field.widget === 'dropdown') {
      const options = staticOptions(field) ?? resolvedOptions;
      if (options && !field.allowCustomValues && !options.some((o) => o.value === v)) {
        return `"${v}" is not an allowed value for ${field.label}`;
      }
      continue;
    }
    switch (field.format) {
      case 'email':
        if (!isEmail(v)) return `"${v}" is not a valid e-mail address`;
        break;
      case 'phone':
        if (!isPhone(v)) return `"${v}" is not a valid phone number`;
        break;
      case 'number':
        if (!NUMBER.test(v)) return `"${v}" is not a number`;
        break;
      case 'url':
        if (!isUrl(v)) return `"${v}" is not a valid URL`;
        break;
      case 'dn':
        if (!isValidDn(v)) return `"${v}" is not a valid distinguished name`;
        break;
      case 'date':
        if (!isDateValue(v)) return `"${v}" is not a date (yyyy-mm-dd)`;
        break;
      default:
        break;
    }
    if (field.pattern) {
      const check = browserCheck(field.pattern);
      // A longer value is left to the server (which refuses one over MAX_PATTERN_INPUT, and says so).
      if (check && v.length <= check.longest && !check.re.test(v)) return `"${v}" does not match the required format for ${field.label}`;
    }
  }
  return undefined;
}

/**
 * Validate submitted values against a form. Unknown attributes and non-writable fields
 * are dropped. For updates, only attributes present in `input` are validated/returned,
 * which lets clients send partial updates.
 */
export function validateFormValues(
  form: FormDefinition,
  input: Record<string, unknown>,
  options: ValidationOptions,
): ValidationResult {
  const byAttr = new Map<string, unknown>();
  for (const [k, v] of Object.entries(input ?? {})) byAttr.set(k.toLowerCase(), v);

  const values: EntryAttributes = {};
  const errors: Record<string, string> = {};

  for (const field of form.fields) {
    const key = field.attribute.toLowerCase();
    if (!isFieldWritable(form, field, options.mode)) continue;
    const present = byAttr.has(key);
    if (!present && options.mode !== 'create') continue;

    const vals = normalizeValues(byAttr.get(key));
    const isRdn = key === form.rdnAttribute.toLowerCase();
    if (isRdn && options.mode === 'create' && vals.length === 0) {
      errors[key] = `${field.label} is required (it names the entry)`;
      continue;
    }
    if (isRdn && vals.length === 0 && present) {
      errors[key] = `${field.label} cannot be empty (it names the entry)`;
      continue;
    }
    const err = validateFieldValues(field, vals, options.resolvedOptions?.[field.id]);
    if (err) {
      errors[key] = err;
      continue;
    }
    values[key] = vals;
  }
  return { values, errors };
}

/** Case-insensitive attribute lookup on an entry. */
export function getAttr(attrs: EntryAttributes | undefined, name: string): string[] {
  if (!attrs) return [];
  return attrs[name.toLowerCase()] ?? [];
}

export function firstAttr(attrs: EntryAttributes | undefined, name: string): string | undefined {
  return getAttr(attrs, name)[0];
}
