import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, setLicenseRefusalHandler, setUnauthorizedHandler } from '../client';
import { downloadEntries, downloadGroupMembers, downloadMembers } from '../hooks';
import { saveBlob } from '../../lib/csv';

interface Saved {
  name: string;
}

/** Stubs fetch with one answer and records the file the browser was handed. */
function setUp(response: Response) {
  const fetchMock = vi.fn(async (_url: string, _init?: RequestInit) => response);
  vi.stubGlobal('fetch', fetchMock);
  vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: vi.fn(() => 'blob:x'), revokeObjectURL: vi.fn() }));
  const saved: Saved[] = [];
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
    saved.push({ name: this.download });
  });
  return { fetchMock, saved };
}

const file = (body: string, disposition: string | null, headers: Record<string, string> = {}) =>
  new Response(body, { status: 200, headers: { ...(disposition ? { 'Content-Disposition': disposition } : {}), ...headers } });

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('exports', () => {
  it('posts the export with the CSRF header and saves it under the server-given name', async () => {
    const { fetchMock, saved } = setUp(
      file('dn,uid\r\n', 'attachment; filename="staff-2026-10-21.csv"', { 'X-DSP-Export-Count': '7', 'X-DSP-Export-Truncated': 'true' }),
    );
    const r = await downloadEntries('def-staff', 'csv', 'ali ce');
    expect(r).toEqual({ count: 7, truncated: true });
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/directories/def-staff/export?format=csv&q=ali+ce');
    expect(init?.method).toBe('POST');
    expect(init?.credentials).toBe('same-origin');
    expect((init?.headers as Record<string, string>)['X-DSP-Request']).toBe('1');
    expect(saved).toEqual([{ name: 'staff-2026-10-21.csv' }]);
  });

  it('posts a group-member export and falls back to a generic name', async () => {
    const { fetchMock, saved } = setUp(file('member\r\n', null));
    await downloadMembers('def-groups', 'cn=eng,ou=groups,dc=x', 'ldif', 'member');
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/directories/def-groups/members/export?dn=cn%3Deng%2Cou%3Dgroups%2Cdc%3Dx&attribute=member&format=ldif');
    expect(init?.method).toBe('POST');
    expect((init?.headers as Record<string, string>)['X-DSP-Request']).toBe('1');
    expect(saved).toEqual([{ name: 'members.ldif' }]);
  });

  it('posts the owners\' export of a group\'s members', async () => {
    const { fetchMock, saved } = setUp(file('name,login,mail,dn,until\r\n', 'attachment; filename="engineering-members-2026-11-25.csv"', { 'X-DSP-Export-Count': '3' }));
    const r = await downloadGroupMembers('def-groups', 'cn=eng,ou=groups,dc=x');
    expect(r).toEqual({ count: 3, truncated: false });
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/groups/def-groups/members/export?dn=cn%3Deng%2Cou%3Dgroups%2Cdc%3Dx');
    expect(init?.method).toBe('POST');
    expect((init?.headers as Record<string, string>)['X-DSP-Request']).toBe('1');
    expect(saved).toEqual([{ name: 'engineering-members-2026-11-25.csv' }]);
  });

  it('reports the server error and saves nothing', async () => {
    const { saved } = setUp(new Response(JSON.stringify({ error: 'You do not have access to this directory' }), { status: 403 }));
    await expect(downloadEntries('def-partners', 'csv')).rejects.toThrow('You do not have access to this directory');
    expect(saved).toEqual([]);
  });

  it('handles an expired session and a license refusal like every other request', async () => {
    // Before: a download only showed the message, so an expired session never led to sign-in (FE-08).
    const unauthorized = vi.fn();
    const refused = vi.fn();
    setUnauthorizedHandler(unauthorized);
    setLicenseRefusalHandler(refused);
    try {
      setUp(new Response(JSON.stringify({ error: 'Your session has expired', code: 'session_expired' }), { status: 401 }));
      const err = await downloadMembers('def-groups', 'cn=eng,dc=x', 'csv', 'member').catch((e: unknown) => e);
      expect(err).toBeInstanceOf(ApiError);
      expect((err as ApiError).status).toBe(401);
      expect(unauthorized).toHaveBeenCalledWith('Your session has expired');

      setUp(new Response(JSON.stringify({ error: 'Read-only license', code: 'license_read_only' }), { status: 403 }));
      await expect(downloadGroupMembers('def-groups', 'cn=eng,dc=x')).rejects.toThrow('Read-only license');
      expect(refused).toHaveBeenCalledWith('license_read_only');

      setUp(new Response('<html>Bad gateway</html>', { status: 502 }));
      await expect(downloadEntries('def-staff', 'csv')).rejects.toThrow('Export failed (502)');
    } finally {
      setUnauthorizedHandler(() => undefined);
      setLicenseRefusalHandler(undefined);
    }
  });
});

/*
 * P2-FEC-16: the file handed to the browser was given up a second after the click. Some browsers
 * begin a large download later than that, and then had nothing left to save.
 */
describe('a file handed to the browser', () => {
  it('is kept long enough for a download that begins late', () => {
    vi.useFakeTimers();
    try {
      const revoke = vi.fn();
      vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: vi.fn(() => 'blob:x'), revokeObjectURL: revoke }));
      vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined);
      saveBlob(new Blob(['a,b\r\n']), 'export.csv');
      vi.advanceTimersByTime(30_000);
      expect(revoke).not.toHaveBeenCalled();
      // And given up in the end, so the memory is not held for as long as the page is open.
      vi.advanceTimersByTime(30_000);
      expect(revoke).toHaveBeenCalledWith('blob:x');
    } finally {
      vi.useRealTimers();
    }
  });
});
