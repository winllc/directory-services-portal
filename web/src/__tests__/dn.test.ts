import { describe, expect, it } from 'vitest';
import { dnEquals, formatDn, isDnUnder, normalizeDn, parentDn, parentDnOrNull, parseDn, rdnValue } from '@dsp/shared';

/*
 * DN helpers (FE-12). Which DNs are valid is in shared/fixtures/validation-parity.json, judged the
 * same way by the server; these are the comparisons and round trips built on the parser.
 */

describe('isDnUnder', () => {
  it('reads a multi-valued RDN in either order', () => {
    expect(isDnUnder('uid=j,cn=b+ou=a,dc=x', 'ou=a+cn=b,dc=x')).toBe(true);
    expect(isDnUnder('cn=b+ou=a,dc=x', 'ou=a+cn=b,dc=x', true)).toBe(false);
    expect(dnEquals('cn=b+ou=a,dc=x', 'OU=A + CN=B, DC=X')).toBe(true);
  });

  it('compares a hex value by what it encodes', () => {
    expect(dnEquals('cn=#0403616263,dc=x', 'cn=abc,dc=x')).toBe(true);
    expect(isDnUnder('uid=j,cn=#0403616263,dc=x', 'cn=ABC,dc=x', true)).toBe(true);
    expect(dnEquals('cn=\\#0403616263', 'cn=abc')).toBe(false);
  });

  it('decodes escapes in quoted values', () => {
    expect(parseDn('cn="a\\2Cb"')[0][0].value).toBe('a,b');
    expect(dnEquals('cn="a\\2Cb",dc=x', 'cn=a\\,b,dc=x')).toBe(true);
    expect(parseDn('cn="\\c3\\a9"')[0][0].value).toBe('é');
  });
});

describe('round trips', () => {
  it('keeps a hex value as hex', () => {
    expect(formatDn(parseDn('CN=#0403616263 , dc=x'))).toBe('CN=#0403616263,dc=x');
    expect(rdnValue('cn=#0403616263,dc=x')).toBe('abc');
  });

  it('keeps an escaped trailing space', () => {
    const rdns = parseDn('ou=a\\ ,dc=x');
    expect(rdns[0][0].value).toBe('a ');
    expect(formatDn(rdns)).toBe('ou=a\\ ,dc=x');
    expect(parseDn('cn=a\\ ')[0][0].value).toBe('a ');
    expect(parseDn('cn=a  ')[0][0].value).toBe('a');
  });

  it('writes back what it reads for values that need escaping', () => {
    for (const dn of ['cn=\\#x,dc=x', 'cn=a\\,b\\+c\\;d,dc=x', 'cn=\\ a\\ ,dc=x', 'cn=a\\"b,dc=x', 'cn=a\\\\b,dc=x']) {
      expect(parseDn(formatDn(parseDn(dn)))).toEqual(parseDn(dn));
    }
  });

  it('separates RDNs with ";" as with ","', () => {
    expect(normalizeDn('cn=a;ou=b')).toBe('cn=a,ou=b');
  });
});

describe('parentDn', () => {
  it('gives the parent, or null when there is none or the DN is not valid', () => {
    expect(parentDn('cn=a,ou=b')).toBe('ou=b');
    expect(parentDnOrNull('cn=a,ou=b')).toBe('ou=b');
    expect(parentDnOrNull('cn=a')).toBe('');
    expect(parentDnOrNull('')).toBeNull();
    expect(parentDnOrNull('cn=a,')).toBeNull();
  });
});
