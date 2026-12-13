/**
 * Distinguished Name helpers (RFC 4514).
 */

export interface Ava {
  type: string;
  /** The value. For a value written as `#` and hex, the BER element's content as UTF-8. */
  value: string;
  /** For a value written as `#` and hex (RFC 4514 2.4): that hex, lower-case, without the `#`. */
  hex?: string;
}

export type Rdn = Ava[];

export class DnParseError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'DnParseError';
  }
}

const isHex = (c: string | undefined) => c !== undefined && /^[0-9a-fA-F]$/.test(c);
const isSeparator = (c: string | undefined) => c === ',' || c === '+' || c === ';';

/**
 * The content of a BER element written in hex, or null when the hex is not exactly one element:
 * a one-byte tag, then a length in short form or in one to three bytes, then that many bytes.
 */
function berContent(hex: string): Uint8Array | null {
  if (hex.length < 4 || hex.length % 2 !== 0) return null;
  const b = new Uint8Array(hex.length / 2);
  for (let k = 0; k < b.length; k++) b[k] = parseInt(hex.slice(2 * k, 2 * k + 2), 16);
  let p = 1;
  let len = b[p++];
  if (len & 0x80) {
    const n = len & 0x7f;
    if (n < 1 || n > 3 || p + n > b.length) return null;
    len = 0;
    for (let k = 0; k < n; k++) len = len * 256 + b[p++];
  }
  return p + len === b.length ? b.subarray(p) : null;
}

const UTF8 = new TextDecoder();

/**
 * Parse a DN string into RDNs (most specific first). Throws DnParseError on malformed input.
 *
 * It accepts what the server's parser (UnboundID's DN) accepts, so the browser refuses no DN the
 * server would take (FE-12): only spaces are skipped around names, separators and values; an
 * attribute type is any run of characters up to a space or "=", except separators; ";" separates
 * RDNs like ","; a backslash and a hex digit must be followed by a second hex digit, and any other
 * escaped character stands for itself, in quoted values too; an unescaped quote may not appear in
 * an unquoted value; and a `#` value must be one BER element in hex.
 */
export function parseDn(dn: string): Rdn[] {
  const input = dn;
  const n = input.length;
  let i = 0;
  const skipSpaces = () => {
    while (i < n && input[i] === ' ') i++;
  };

  skipSpaces();
  if (i >= n) return [];

  // Escaped bytes are collected and decoded together, so a multi-byte UTF-8 character written as
  // escapes (\c3\a9) becomes one character.
  let value = '';
  const bytes: number[] = [];
  const flush = () => {
    if (bytes.length) {
      value += UTF8.decode(new Uint8Array(bytes));
      bytes.length = 0;
    }
  };
  /** Reads the escape at `i` (a backslash), into `value` or `bytes`. */
  const readEscape = () => {
    const next = input[i + 1];
    if (next === undefined) throw new DnParseError('Dangling escape at end of DN');
    if (isHex(next)) {
      if (!isHex(input[i + 2])) throw new DnParseError(`Escape "\\${next}" needs two hex digits`);
      bytes.push(parseInt(input.slice(i + 1, i + 3), 16));
      i += 3;
    } else {
      flush();
      value += next;
      i += 2;
    }
  };

  const rdns: Rdn[] = [];
  let current: Rdn = [];
  for (;;) {
    // attribute type
    const start = i;
    while (i < n && input[i] !== '=' && input[i] !== ' ') {
      if (isSeparator(input[i])) throw new DnParseError(`Missing "=" in DN component near position ${i}`);
      i++;
    }
    const type = input.slice(start, i);
    skipSpaces();
    if (input[i] !== '=') throw new DnParseError(type ? `Missing "=" after "${type}" in DN` : 'Missing "=" in DN component');
    if (type === '') throw new DnParseError('Missing attribute type in DN');
    i++;
    skipSpaces();

    // attribute value
    value = '';
    let hex: string | undefined;
    if (input[i] === '#') {
      const from = ++i;
      while (isHex(input[i])) i++;
      hex = input.slice(from, i).toLowerCase();
      if (i < n && input[i] !== ' ' && !isSeparator(input[i])) throw new DnParseError('Invalid hex value in DN');
      const content = berContent(hex);
      if (!content) throw new DnParseError(`"#${hex}" is not a BER-encoded value`);
      value = UTF8.decode(content);
      skipSpaces();
    } else if (input[i] === '"') {
      i++;
      while (i < n && input[i] !== '"') {
        if (input[i] === '\\') {
          readEscape();
        } else {
          flush();
          value += input[i++];
        }
      }
      if (i >= n) throw new DnParseError('Unterminated quoted value in DN');
      flush();
      i++;
      skipSpaces();
    } else {
      let trailingSpaces = 0;
      while (i < n && !isSeparator(input[i])) {
        const c = input[i];
        if (c === '\\') {
          readEscape();
          trailingSpaces = 0;
          continue;
        }
        if (c === '"') throw new DnParseError('Unescaped quote in DN value');
        flush();
        value += c;
        trailingSpaces = c === ' ' ? trailingSpaces + 1 : 0;
        i++;
      }
      flush();
      if (trailingSpaces > 0) value = value.slice(0, value.length - trailingSpaces);
    }
    if (i < n && !isSeparator(input[i])) throw new DnParseError(`Unexpected "${input[i]}" after a DN value`);
    current.push(hex === undefined ? { type, value } : { type, value, hex });

    if (i >= n) break;
    if (input[i++] !== '+') {
      rdns.push(current);
      current = [];
    }
    skipSpaces();
    if (i >= n) throw new DnParseError('DN ends with a separator');
  }
  rdns.push(current);
  return rdns;
}

/** Escape an attribute value for use inside a DN (RFC 4514 section 2.4). */
export function escapeDnValue(value: string): string {
  let out = '';
  for (let i = 0; i < value.length; i++) {
    const c = value[i];
    if (c === '\0') {
      out += '\\00';
    } else if (',+"\\<>;='.includes(c)) {
      out += '\\' + c;
    } else if ((i === 0 && (c === ' ' || c === '#')) || (i === value.length - 1 && c === ' ')) {
      out += '\\' + c;
    } else {
      out += c;
    }
  }
  return out;
}

export function formatRdn(rdn: Rdn): string {
  return rdn.map((a) => `${a.type}=${a.hex !== undefined ? `#${a.hex}` : escapeDnValue(a.value)}`).join('+');
}

export function formatDn(rdns: Rdn[]): string {
  return rdns.map(formatRdn).join(',');
}

/** A hex value compares by its content, as the server compares it. */
function normalizeAva(a: Ava): Ava {
  return { type: a.type.toLowerCase(), value: a.value.trim().replace(/\s+/g, ' ').toLowerCase() };
}

const byTypeThenValue = (a: Ava, b: Ava) =>
  a.type !== b.type ? (a.type < b.type ? -1 : 1) : a.value === b.value ? 0 : a.value < b.value ? -1 : 1;

/** An RDN's canonical text: its values normalized, in a fixed order (cn=a+sn=b is sn=b+cn=a). */
function normalizeRdn(rdn: Rdn): string {
  return formatRdn(rdn.map(normalizeAva).sort(byTypeThenValue));
}

/** Canonical, case-insensitive representation used for comparisons. */
export function normalizeDn(dn: string): string {
  return parseDn(dn).map(normalizeRdn).join(',');
}

export function isValidDn(dn: string): boolean {
  try {
    return parseDn(dn).length > 0;
  } catch {
    return false;
  }
}

export function dnEquals(a: string, b: string): boolean {
  try {
    return normalizeDn(a) === normalizeDn(b);
  } catch {
    return false;
  }
}

/**
 * True when `dn` equals `base` or lives beneath it.
 * With `strict`, `dn` must be a proper descendant.
 */
export function isDnUnder(dn: string, base: string, strict = false): boolean {
  try {
    const d = parseDn(dn).map(normalizeRdn);
    const b = parseDn(base).map(normalizeRdn);
    if (b.length === 0) return strict ? d.length > 0 : true; // root DSE contains everything
    if (d.length < b.length || (strict && d.length === b.length)) return false;
    const offset = d.length - b.length;
    return b.every((rdn, idx) => rdn === d[offset + idx]);
  } catch {
    return false;
  }
}

/** Number of RDNs between `dn` and `base` (0 = same). -1 if not under. */
export function dnDepthBelow(dn: string, base: string): number {
  if (!isDnUnder(dn, base)) return -1;
  return parseDn(dn).length - parseDn(base).length;
}

export function parentDn(dn: string): string {
  const rdns = parseDn(dn);
  return formatDn(rdns.slice(1));
}

/** The parent of `dn`, or null when it has none or is not a valid DN. */
export function parentDnOrNull(dn: string): string | null {
  try {
    const rdns = parseDn(dn);
    return rdns.length ? formatDn(rdns.slice(1)) : null;
  } catch {
    return null;
  }
}

export function rdnOf(dn: string): Rdn {
  const rdns = parseDn(dn);
  if (!rdns.length) throw new DnParseError('Empty DN has no RDN');
  return rdns[0];
}

/** First value of the RDN, handy for display ("cn=Jane Doe,ou=people" -> "Jane Doe"). */
export function rdnValue(dn: string): string {
  try {
    return rdnOf(dn)[0].value;
  } catch {
    return dn;
  }
}

export function buildDn(rdnAttribute: string, rdnValueStr: string, parent: string): string {
  const rdn = `${rdnAttribute}=${escapeDnValue(rdnValueStr)}`;
  return parent.trim() ? `${rdn},${parent.trim()}` : rdn;
}
