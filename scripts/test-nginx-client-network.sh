#!/usr/bin/env bash
# Checks the key the web tier's limits count requests by ($dsp_client_network in the nginx
# templates): an IPv6 address counts as its /64 network however nginx writes it, an IPv4 address
# as itself, and two addresses share a key only in the same /64. It runs a real nginx on a local
# port with the map of each template, sends it some 20,000 client addresses through a trusted
# X-Forwarded-For, and compares each key with the network computed here; then checks that a
# limit keyed this way is shared by a /64 and by nothing else. CI runs it (the "bundle" job).
#
#   scripts/test-nginx-client-network.sh
#
# Needs nginx (with the realip module, as distributions build it), python3 and a free local port.
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
command -v nginx >/dev/null || { echo "nginx is needed." >&2; exit 2; }
command -v python3 >/dev/null || { echo "python3 is needed." >&2; exit 2; }
work="$(mktemp -d)"
pid=""
# shellcheck disable=SC2317 # called by the trap
cleanup() {
  [ -z "$pid" ] || kill "$pid" 2>/dev/null || true
  rm -rf "$work"
}
trap cleanup EXIT

failed=0
# The limits are counted by that key only if the zones name it. The containers' zone lines are
# written by the entrypoint (scripts/package.sh checks the native site's): each must use the key
# this script tests, or the checks below pass on a map nothing uses.
entrypoint="$ROOT/web/nginx/entrypoint.sh"
zones="$(grep -c 'limit_req_zone ' "$entrypoint" || true)"
# shellcheck disable=SC2016 # the nginx variable as the entrypoint writes it
keyed="$(grep -c 'limit_req_zone \\$dsp_client_network zone=' "$entrypoint" || true)"
if [ "$zones" -lt 2 ] || [ "$zones" != "$keyed" ]; then
  echo "web/nginx/entrypoint.sh: $zones limit zone(s), $keyed of them counted by \$dsp_client_network (expected all, at least 2)" >&2
  failed=1
fi
for template in "$ROOT/web/nginx/templates/default.conf.template" "$ROOT/web/nginx/templates-mtls/default.conf.template"; do
  name="$(basename "$(dirname "$template")")"
  # The map as the template has it: from its first line to the closing brace.
  awk '/^map \$remote_addr \$dsp_client_network \{$/ {on=1} on {print} on && /^\}$/ {exit}' "$template" > "$work/map.conf"
  grep -q '^}$' "$work/map.conf" || { echo "$name: the template has no \$dsp_client_network map" >&2; exit 1; }
  # shellcheck disable=SC2016 # the template's own placeholders, not this shell's variables
  if ! grep -q '^${DSP_SIGN_IN_ZONE}$' "$template" || ! grep -q '^${DSP_SSO_ZONE}$' "$template"; then
    echo "$name: the template lacks a limit zone line" >&2; exit 1
  fi
  port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
  mkdir -p "$work/tmp"
  cat > "$work/nginx.conf" <<CONF
daemon off;
pid $work/nginx.pid;
error_log $work/error.log;
events {}
http {
    access_log off;
    client_body_temp_path $work/tmp/body;
    proxy_temp_path $work/tmp/proxy;
    fastcgi_temp_path $work/tmp/fastcgi;
    uwsgi_temp_path $work/tmp/uwsgi;
    scgi_temp_path $work/tmp/scgi;
    keepalive_requests 100000;
    include $work/map.conf;
    limit_req_zone \$dsp_client_network zone=test:1m rate=1r/m;
    server {
        listen 127.0.0.1:$port;
        set_real_ip_from 127.0.0.1;
        real_ip_header X-Forwarded-For;
        location = /key { return 200 "\$remote_addr \$dsp_client_network\n"; }
        # Proxied, as the sign-in routes are; "return" here would answer in the rewrite phase, before any limit is looked at.
        location = /limited { limit_req zone=test burst=2 nodelay; limit_req_status 429; proxy_pass http://127.0.0.1:$port/key; }
    }
}
CONF
  nginx -t -q -c "$work/nginx.conf" 2>"$work/test.log" || { echo "$name: nginx refuses the map:" >&2; cat "$work/test.log" >&2; exit 1; }
  nginx -c "$work/nginx.conf" 2>>"$work/test.log" &
  pid=$!
  if python3 - "$port" "$name" <<'PY'
import http.client, ipaddress, random, sys, time

port, name = int(sys.argv[1]), sys.argv[2]
for _ in range(100):
    try:
        probe = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
        probe.request("GET", "/key")
        probe.getresponse().read()
        probe.close()
        break
    except OSError:
        time.sleep(0.05)
else:
    sys.exit(name + ": nginx did not start")

conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)

def ask(path, address):
    conn.request("GET", path, headers={"X-Forwarded-For": address})
    answer = conn.getresponse()
    return answer.status, answer.read().decode().strip()

def expected(address):
    ip = ipaddress.ip_address(address)
    if ip.version == 4 or ip.ipv4_mapped is not None:
        return None  # counts as itself, as nginx writes it
    groups = ip.exploded.split(":")[:4]
    return ":".join(format(int(g, 16), "x") for g in groups) + "::/64"

random.seed(20261223)
def group(zero):
    return 0 if random.random() < zero else random.choice([random.getrandbits(16), random.getrandbits(4), 1, 0xffff])

addresses = ["::", "::1", "1::", "1::2", "fe80::1", "2001:db8::1", "2001:db8:1::5", "2001:db8:1:0:1:2:3:4", "2001:db8:1::a:b:c",
             "2001:db8:1:2::", "2001:db8:1:2::5", "2001:db8:1:2:3:4:5:6", "2001:db8:0:1::5", "2001:0:0:1::5", "2001::1:0:0:0:5",
             "0:0:0:1::", "0:0:1::", "0:1::", "::1:2:3:4:5", "::1:2:3:4:5:6", "::1:2:3:4:5:6:7", "1::3:4:5:6:7:8", "1:2::4:5:6:7:8",
             "1::4:5:6:7:8", "1:2::5:6:7:8", "1:2:3::5:6:7:8", "1:2:3:4::6:7:8", "1:0:0:4::", "1:0:0:4:5::", "ffff:ffff:ffff:ffff::",
             "::ffff:0:1", "::fffe:192.0.2.1", "64:ff9b::192.0.2.1", "2001:DB8:AB:CD::1"]
for zero in (0.0, 0.3, 0.6, 0.85):
    for _ in range(5000):
        addresses.append(str(ipaddress.IPv6Address(":".join(format(group(zero), "x") for _ in range(8)))))

problems, keys = [], {}
for address in addresses:
    status, text = ask("/key", address)
    written, _, key = text.partition(" ")
    want = expected(address)
    if status != 200 or key != (want if want is not None else written):
        problems.append(f"{address}: nginx writes {written!r}, key {key!r}, expected {want!r}")
    keys.setdefault(key, set()).add(ipaddress.ip_network(address + "/64", strict=False))
for key, networks in keys.items():
    if len(networks) > 1:
        problems.append(f"the key {key} is shared by {len(networks)} networks: {sorted(map(str, networks))[:3]}")

# IPv4, and an IPv4 client written as an IPv6 address, count as themselves.
for address in ("192.0.2.1", "198.51.100.77", "::ffff:192.0.2.1", "::ffff:c000:201"):
    status, text = ask("/key", address)
    written, _, key = text.partition(" ")
    if status != 200 or key != written or "/64" in key:
        problems.append(f"{address}: key {key!r}, expected the address itself ({written!r})")
a, b = ask("/key", "::ffff:192.0.2.1")[1].split(" ")[1], ask("/key", "::ffff:192.0.2.2")[1].split(" ")[1]
if a == b:
    problems.append("two IPv4 clients written as IPv6 addresses share the key " + a)

# A limit keyed this way: 1 a minute in a burst of 2, so the first three requests of a network pass.
def limited(address):
    return ask("/limited", address)[0]
first = [limited("2001:db8:77:1::%x" % (i + 1)) for i in range(3)]
if first != [200, 200, 200]:
    problems.append(f"the first three requests of a network: {first}")
for address in ("2001:db8:77:1::99", "2001:db8:77:1:ffff:ffff:ffff:ffff", "2001:db8:77:1:0:1::"):
    if limited(address) != 429:
        problems.append(f"{address} is in the network that used its limit up, and was let through")
for address in ("2001:db8:77:2::1", "2001:db8:77::1", "2001:db8:77:1000::1", "192.0.2.50"):
    if limited(address) != 200:
        problems.append(f"{address} is outside the network that used its limit up, and was refused")
for i in range(3):
    limited("192.0.2.60")
if limited("192.0.2.60") != 429 or limited("192.0.2.61") != 200:
    problems.append("IPv4 addresses are not limited each by itself")

if problems:
    print(f"{name}: {len(problems)} problem(s) in {len(addresses)} addresses:", file=sys.stderr)
    for p in problems[:20]:
        print("  " + p, file=sys.stderr)
    sys.exit(1)
print(f"{name}: {len(addresses)} addresses, {len(keys)} keys: every IPv6 address counts as its /64, every other as itself")
PY
  then :; else failed=1; fi
  kill "$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true
  pid=""
done
exit "$failed"
