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
          out += escape(true);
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

const BROWSER_PATTERNS = new Map<string, RegExp | null>();

/**
 * The browser's version of a field pattern (anchored, as the server anchors it), or null when the
 * browser cannot check it the way the server does; such a pattern is checked only on save.
 */
export function browserPattern(pattern: string): RegExp | null {
  if (BROWSER_PATTERNS.has(pattern)) return BROWSER_PATTERNS.get(pattern)!;
  let re: RegExp | null;
  try {
    re = new RegExp(`^(?:${translate(pattern)})$`, 'u');
  } catch {
    re = null;
  }
  if (BROWSER_PATTERNS.size >= 256) BROWSER_PATTERNS.clear();
  BROWSER_PATTERNS.set(pattern, re);
  return re;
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

const daysIn = (y: number, mo: number) => new Date(Date.UTC(y, mo, 0)).getUTCDate();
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
  return +y >= 1 && validDate(+y, +mo, +d) && +h <= 23 && +mi <= 59 && +sec <= 59 && +oh <= 23 && +om <= 59;
}

export function normalizeValues(raw: unknown): string[] {
  if (raw === undefined || raw === null) return [];
  const list = Array.isArray(raw) ? raw : [raw];
  const out: string[] = [];
  for (const v of list) {
    if (v === undefined || v === null) continue;
    const s = String(v).trim();
    if (s !== '' && !out.includes(s)) out.push(s);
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
      const re = browserPattern(field.pattern);
      if (re && !re.test(v)) return `"${v}" does not match the required format for ${field.label}`;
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
