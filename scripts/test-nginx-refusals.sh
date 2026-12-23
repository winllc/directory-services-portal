#!/usr/bin/env bash
# Checks what the web tier answers on /api when it refuses a request itself: a body over
# MAX_BODY_SIZE (413) and a sign-in over the per-address limit (429) get the API's error format
# (JSON with "error" and "code") and the server's security headers, so the page can show why;
# a body under the limit reaches the API. Each template is rendered by the containers' own
# entrypoint and served by a real nginx on local ports, in front of a stand-in API. CI runs it
# (the "bundle" job).
#
#   scripts/test-nginx-refusals.sh
#
# Needs nginx, python3, envsubst (gettext) and openssl, and free local ports.
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
for tool in nginx python3 envsubst openssl; do
  command -v "$tool" >/dev/null || { echo "$tool is needed." >&2; exit 2; }
done
work="$(mktemp -d)"
# Started by root, nginx's workers run as another user: let them into the directory.
chmod 755 "$work"
pids=""
# shellcheck disable=SC2317 # called by the trap
cleanup() {
  for p in $pids; do kill "$p" 2>/dev/null || true; done
  rm -rf "$work"
}
trap cleanup EXIT
free_port() { python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])'; }

# The stand-in API: answers a POST with the number of bytes it was sent.
cat > "$work/api.py" <<'PY'
import http.server, sys

class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        sent = len(self.rfile.read(int(self.headers.get("Content-Length", 0))))
        body = ('{"received":%d}' % sent).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass

http.server.ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
PY
api_port="$(free_port)"
python3 "$work/api.py" "$api_port" &
pids="$pids $!"

# The entrypoint as shipped, writing into this directory instead of the image's.
entrypoint="$work/entrypoint.sh"
# shellcheck disable=SC2016 # the variable is for the copy to read, not this shell
sed 's|^output_dir=.*|output_dir="$DSP_TEST_OUTPUT_DIR"|' "$ROOT/web/nginx/entrypoint.sh" > "$entrypoint"
# shellcheck disable=SC2016 # as above
grep -q '^output_dir="$DSP_TEST_OUTPUT_DIR"$' "$entrypoint" || { echo "web/nginx/entrypoint.sh has no output_dir line" >&2; exit 1; }

# A throw-away certificate for the HTTPS template (it stands in for the server's and the CA's).
openssl req -x509 -newkey rsa:2048 -nodes -keyout "$work/server.key" -out "$work/server.pem" -days 2 \
  -subj "/CN=localhost" 2>/dev/null
chmod 644 "$work/server.key"

failed=0
for name in templates templates-mtls; do
  out="$work/$name"
  mkdir -p "$out/conf" "$out/tmp"
  port="$(free_port)"
  other_port="$(free_port)"
  # A limit of 2 KB and three sign-ins a minute, so that small requests reach both.
  DSP_TEST_OUTPUT_DIR="$out/conf" NGINX_ENVSUBST_TEMPLATE_DIR="$ROOT/web/nginx/$name" NGINX_LOCAL_RESOLVERS=127.0.0.1 \
    API_URL="http://127.0.0.1:$api_port" MAX_BODY_SIZE=2k WEB_SIGN_IN_LIMIT_PER_MINUTE=3 \
    sh "$entrypoint" true 2>"$out/render.log" || { echo "$name: the entrypoint failed:" >&2; cat "$out/render.log" >&2; exit 1; }
  site="$out/conf/default.conf"
  [ -f "$site" ] || { echo "$name: the entrypoint wrote no default.conf" >&2; exit 1; }
  # Local ports and the throw-away certificate in place of the image's.
  if [ "$name" = templates-mtls ]; then
    scheme=https
    sed -i -e "s|listen 8443 ssl;|listen 127.0.0.1:$port ssl;|" -e "s|listen 8080;|listen 127.0.0.1:$other_port;|" \
      -e "s|/etc/nginx/tls/server.pem|$work/server.pem|" -e "s|/etc/nginx/tls/server.key|$work/server.key|" \
      -e "s|/etc/nginx/tls/ca.pem|$work/server.pem|" "$site"
  else
    scheme=http
    sed -i -e "s|listen 8080;|listen 127.0.0.1:$port;|" "$site"
  fi
  grep -q "listen 127.0.0.1:$port" "$site" || { echo "$name: the template has no listen line to point at a local port" >&2; exit 1; }
  cat > "$out/nginx.conf" <<CONF
daemon off;
pid $out/nginx.pid;
error_log $out/error.log;
events {}
http {
    access_log off;
    default_type application/octet-stream;
    large_client_header_buffers 4 32k;
    client_body_temp_path $out/tmp/body;
    proxy_temp_path $out/tmp/proxy;
    fastcgi_temp_path $out/tmp/fastcgi;
    uwsgi_temp_path $out/tmp/uwsgi;
    scgi_temp_path $out/tmp/scgi;
    include $site;
}
CONF
  nginx -t -q -c "$out/nginx.conf" 2>"$out/test.log" || { echo "$name: nginx refuses the rendered template:" >&2; cat "$out/test.log" >&2; exit 1; }
  nginx -c "$out/nginx.conf" 2>>"$out/test.log" &
  nginx_pid=$!
  pids="$pids $nginx_pid"
  if python3 - "$scheme" "$port" "$name" <<'PY'
import http.client, json, ssl, sys, time

scheme, port, name = sys.argv[1], int(sys.argv[2]), sys.argv[3]

def connection():
    if scheme == "https":
        return http.client.HTTPSConnection("127.0.0.1", port, timeout=10, context=ssl._create_unverified_context())
    return http.client.HTTPConnection("127.0.0.1", port, timeout=10)

def post(path, size):
    c = connection()
    try:
        c.request("POST", path, body=b"x" * size, headers={"Content-Type": "application/octet-stream"})
        r = c.getresponse()
        return r.status, {k.lower(): v for k, v in r.getheaders()}, r.read()
    finally:
        c.close()

for _ in range(100):
    try:
        connection().connect()
        break
    except OSError:
        time.sleep(0.1)
else:
    sys.exit(f"{name}: nginx did not start")

problems = []

def check(what, ok, got):
    if not ok:
        problems.append(f"{what}: got {got}")

def refusal(what, answer, status, code):
    got_status, headers, body = answer
    check(f"{what}: status", got_status == status, got_status)
    check(f"{what}: Content-Type", headers.get("content-type", "").startswith("application/json"), headers.get("content-type"))
    try:
        parsed = json.loads(body)
    except ValueError:
        parsed = {}
    check(f"{what}: code", parsed.get("code") == code, body[:120])
    check(f"{what}: a message to show", isinstance(parsed.get("error"), str) and len(parsed.get("error", "")) > 10, body[:120])
    # The server's security headers are on its own answers too.
    check(f"{what}: X-Content-Type-Options", headers.get("x-content-type-options") == "nosniff", headers.get("x-content-type-options"))
    check(f"{what}: Content-Security-Policy", "content-security-policy" in headers, sorted(headers))

# Under the limit: the API gets the body.
status, _, body = post("/api/transfer/import", 1500)
check("an upload under MAX_BODY_SIZE reaches the API", status == 200 and body == b'{"received":1500}', (status, body[:80]))
# Over it: refused by nginx, in the API's error format, wherever under /api it was sent.
for path in ("/api/transfer/import", "/api/auth/login", "/api/auth/sso/saml/acs"):
    answer = post(path, 3000)
    refusal(f"an upload over MAX_BODY_SIZE to {path}", answer, 413, "too_large")
    check(f"the message for {path} names the setting", b"MAX_BODY_SIZE" in answer[2], answer[2][:120])
# The sign-in limit (three a minute here) still answers in its own words.
answers = [post("/api/auth/login", 20) for _ in range(8)]
statuses = [a[0] for a in answers]
check("sign-ins within the limit reach the API", statuses[0] == 200, statuses)
limited = [a for a in answers if a[0] == 429]
check("sign-ins over the limit are refused", len(limited) >= 1, statuses)
if limited:
    refusal("a sign-in over the limit", limited[0], 429, "rate_limited")

if problems:
    print(f"{name}:", file=sys.stderr)
    for p in problems:
        print(f"  {p}", file=sys.stderr)
    sys.exit(1)
print(f"{name}: an upload over MAX_BODY_SIZE and a sign-in over the limit are refused in the API's error format")
PY
  then :; else failed=1; fi
  kill "$nginx_pid" 2>/dev/null || true
  wait "$nginx_pid" 2>/dev/null || true
done
exit "$failed"
