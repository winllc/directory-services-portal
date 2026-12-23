export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
    readonly details?: Record<string, string>,
    /** Machine-readable reason, e.g. "license_required", "license_read_only", "feature_not_licensed". */
    readonly code?: string,
  ) {
    super(message);
    this.name = 'ApiError';
  }
}

/**
 * The server says that what was asked for does not exist, as opposed to a request that failed
 * (P2-FEP-09): only then does a page say "not found".
 */
export const isNotFound = (e: unknown) => e instanceof ApiError && e.status === 404;

type Method = 'GET' | 'POST' | 'PUT' | 'DELETE';

/** The code of the error for a 2xx answer that is not the API's (see request). */
export const UNEXPECTED_ANSWER = 'unexpected_answer';

/**
 * Called whenever the server reports the session is gone, with the server's explanation when the
 * session expired (idle or absolute timeout).
 */
let onUnauthorized: ((expired?: string) => void) | undefined;
export function setUnauthorizedHandler(fn: (expired?: string) => void) {
  onUnauthorized = fn;
}

interface RequestOptions {
  /**
   * Polling the user didn't ask for (job progress, license and audit status): sent with
   * X-DSP-Background, so it doesn't count as activity and an unattended session still times out.
   */
  background?: boolean;
  /**
   * Ends the request when the page no longer wants its answer (a query the user moved on from):
   * TanStack Query's signal, passed on by the queries that search as the user types.
   */
  signal?: AbortSignal;
  /** Extra request headers (e.g. the tab's id for searches a newer one replaces). */
  headers?: Record<string, string>;
}

/**
 * Called when the server refuses a request because of the license (403 license_required or
 * license_read_only): the license changed under the client, so its status is re-read and the
 * app routes to the license screen (administrators) or the "not licensed" page (everyone else).
 */
let onLicenseRefusal: ((code: string) => void) | undefined;
export function setLicenseRefusalHandler(fn: ((code: string) => void) | undefined) {
  onLicenseRefusal = fn;
}

async function request<T>(method: Method, url: string, body?: unknown, contentType = 'application/json', options: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  // Every request: the server checks it on changes (CSRF), and only signs in with a certificate on a
  // GET of /api/auth/me that carries it (another site can't add it).
  headers['X-DSP-Request'] = '1';
  if (options.background) headers['X-DSP-Background'] = '1';
  if (body !== undefined) headers['Content-Type'] = contentType;
  if (options.headers) Object.assign(headers, options.headers);
  const res = await fetch(url, {
    method,
    headers,
    credentials: 'same-origin',
    signal: options.signal,
    body: body === undefined ? undefined : contentType === 'application/json' ? JSON.stringify(body) : (body as string),
  });
  if (res.status === 204) return undefined as T;
  const text = await res.text();
  let data: unknown = undefined;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      // P2-FEC-14: the API answers in JSON. A 2xx with anything else came from something in front
      // of it (a gateway's sign-in page, a maintenance page, a captive portal). Handed on as data,
      // that page's text ended up where a list was expected and the code using it failed.
      if (res.ok) throw new ApiError(res.status, 'Unexpected answer from the server', undefined, UNEXPECTED_ANSWER);
      data = text;
    }
  }
  if (!res.ok) {
    const err = (data ?? {}) as { error?: string; details?: Record<string, string>; code?: string };
    if (res.status === 401 && !url.endsWith('/auth/login')) onUnauthorized?.(err.code === 'session_expired' ? err.error : undefined);
    if (res.status === 403 && (err.code === 'license_required' || err.code === 'license_read_only')) onLicenseRefusal?.(err.code);
    throw new ApiError(res.status, err.error ?? `Request failed (${res.status})`, err.details, err.code);
  }
  return data as T;
}

/**
 * The error a failed response stands for, for callers that fetch themselves (file downloads):
 * with the same session-expiry and license handling as every other request (FE-08).
 */
export async function responseError(res: Response, fallback: string): Promise<ApiError> {
  let err: { error?: string; details?: Record<string, string>; code?: string } = {};
  try {
    err = ((await res.json()) as typeof err | null) ?? {};
  } catch {
    // not JSON
  }
  if (res.status === 401) onUnauthorized?.(err.code === 'session_expired' ? err.error : undefined);
  if (res.status === 403 && (err.code === 'license_required' || err.code === 'license_read_only')) onLicenseRefusal?.(err.code);
  return new ApiError(res.status, err.error ?? `${fallback} (${res.status})`, err.details, err.code);
}

export const api = {
  get: <T>(url: string, options?: RequestOptions) => request<T>('GET', url, undefined, undefined, options),
  post: <T>(url: string, body?: unknown, options?: RequestOptions) => request<T>('POST', url, body ?? {}, undefined, options),
  put: <T>(url: string, body?: unknown) => request<T>('PUT', url, body ?? {}),
  del: <T = void>(url: string) => request<T>('DELETE', url),
  /** POST a text body (e.g. a license file) as text/plain, or another text type. */
  postText: <T>(url: string, text: string, contentType = 'text/plain; charset=utf-8') => request<T>('POST', url, text, contentType),
};

export const dnParam = (dn: string) => `dn=${encodeURIComponent(dn)}`;

export function qs(params: Record<string, string | number | undefined>): string {
  const p = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) if (v !== undefined && v !== '') p.set(k, String(v));
  const s = p.toString();
  return s ? `?${s}` : '';
}
