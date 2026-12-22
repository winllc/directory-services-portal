#!/bin/sh
# Renders ${NGINX_ENVSUBST_TEMPLATE_DIR}/*.template into /opt/app-root/etc/dsp.d/*.conf, then runs
# the command (nginx). Only the variables below are substituted, so nginx's own $variables are
# left alone. Settings: API_URL, HTTPS_PORT_SUFFIX, NGINX_LOCAL_RESOLVERS, ENS_CSP_REPORT_ONLY,
# PUBLIC_HOST, WEB_TRUSTED_PROXIES, WEB_SIGN_IN_LIMIT_PER_MINUTE, WEB_SSO_LIMIT_PER_MINUTE and,
# for X.509 sign-in, X509_PROXY_SECRET_FILE / X509_PROXY_SECRET, X509_HEADER and X509_EDGE_TERMINATION.
set -eu

template_dir="${NGINX_ENVSUBST_TEMPLATE_DIR:-/etc/nginx/templates}"
output_dir=/opt/app-root/etc/dsp.d

# DNS server for runtime resolution of the API host: only the first nameserver, which is the
# container runtime's own resolver (Docker 127.0.0.11, Podman's aardvark-dns). nginx would
# rotate between all listed servers, and host/corporate DNS servers (which Podman also lists)
# don't know service names such as "api": every other lookup would fail with a 502.
# Set NGINX_LOCAL_RESOLVERS to override (IPv6 addresses in brackets).
if [ -z "${NGINX_LOCAL_RESOLVERS:-}" ]; then
    NGINX_LOCAL_RESOLVERS=$(awk '$1 == "nameserver" { if ($2 ~ ":") print "[" $2 "]"; else print $2; exit }' /etc/resolv.conf)
fi
export NGINX_LOCAL_RESOLVERS API_URL="${API_URL:-http://api:3001}" HTTPS_PORT_SUFFIX="${HTTPS_PORT_SUFFIX:-}"
if [ -z "$(echo "$NGINX_LOCAL_RESOLVERS" | tr -d " ")" ]; then
    echo "dsp-entrypoint: no nameserver in /etc/resolv.conf; set NGINX_LOCAL_RESOLVERS" >&2
    exit 1
fi

# The largest request body (schema and entry imports): MAX_BODY_SIZE, an nginx size such as 5m.
DSP_MAX_BODY_SIZE="${MAX_BODY_SIZE:-5m}"
case "$DSP_MAX_BODY_SIZE" in
    ''|*[!0-9kKmM]*|[kKmM]*|*[kKmM]?*)
        echo "dsp-entrypoint: MAX_BODY_SIZE must be a size such as 5m, 10m or 5242880, not $DSP_MAX_BODY_SIZE" >&2
        exit 1 ;;
esac
export DSP_MAX_BODY_SIZE

# Content-Security-Policy, or only reported (ENS_CSP_REPORT_ONLY=true: an escape hatch for a page
# the policy breaks, not a setting to keep).
case "${ENS_CSP_REPORT_ONLY:-false}" in
    false) DSP_CSP_HEADER=Content-Security-Policy ;;
    true) DSP_CSP_HEADER=Content-Security-Policy-Report-Only ;;
    *)
        echo "dsp-entrypoint: ENS_CSP_REPORT_ONLY must be true or false" >&2
        exit 1 ;;
esac
export DSP_CSP_HEADER

# The host (and port) users reach the portal at, sent to the API as X-Forwarded-Host (redirect
# URIs and the SAML entity id are built from it). Set PUBLIC_HOST (e.g. portal.example.com) so a
# client's Host header can't choose it; empty: the Host the client sent, as before.
case "${PUBLIC_HOST:-}" in
    "") DSP_FORWARDED_HOST='$http_host' ;;
    *[!A-Za-z0-9.:-]*)
        echo "dsp-entrypoint: PUBLIC_HOST must be a host name with an optional :port" >&2
        exit 1 ;;
    *) DSP_FORWARDED_HOST="$PUBLIC_HOST" ;;
esac
export DSP_FORWARDED_HOST

# Proxies in front of this one (an ingress controller, a load balancer, a TLS proxy on the host)
# whose X-Forwarded-For names the real client: WEB_TRUSTED_PROXIES, addresses or CIDRs separated
# by commas or spaces. Without it every client behind such a proxy has the proxy's address, and the
# API's per-address limits count them together. Only the listed proxies are believed, so list
# nothing a client can reach this server from.
nl4='
    '
nl12='
            '
DSP_REAL_IP="# WEB_TRUSTED_PROXIES is empty: the client address is the connecting peer's"
case "${WEB_TRUSTED_PROXIES:-}" in
    *[!0-9A-Fa-f.:/,\ ]*)
        echo "dsp-entrypoint: WEB_TRUSTED_PROXIES must be IP addresses or CIDRs separated by commas or spaces" >&2
        exit 1 ;;
esac
trusted=$(printf '%s' "${WEB_TRUSTED_PROXIES:-}" | tr ',' ' ')
if [ -n "$(echo "$trusted" | tr -d ' ')" ]; then
    DSP_REAL_IP=""
    for proxy in $trusted; do
        case "$proxy" in
            */0|*/*/*|/*|*/)
                echo "dsp-entrypoint: WEB_TRUSTED_PROXIES: $proxy is not an address or CIDR of a proxy" >&2
                exit 1 ;;
        esac
        DSP_REAL_IP="${DSP_REAL_IP}set_real_ip_from $proxy;${nl4}"
    done
    DSP_REAL_IP="${DSP_REAL_IP}real_ip_header X-Forwarded-For;${nl4}real_ip_recursive on;"
fi
export DSP_REAL_IP

# Sign-in requests (/api/auth/login, /x509, /consent) per client address a minute, in a burst of
# as many: WEB_SIGN_IN_LIMIT_PER_MINUTE (default 60; 0 = no limit here). Keep it at least twice the
# API's LOGIN_RATE_LIMIT_PER_MINUTE (a sign-in is a consent and a login, which the API counts
# apart), so the API, which records refusals in the audit trail, normally answers first.
sign_in_limit="${WEB_SIGN_IN_LIMIT_PER_MINUTE:-60}"
case "$sign_in_limit" in
    ''|*[!0-9]*)
        echo "dsp-entrypoint: WEB_SIGN_IN_LIMIT_PER_MINUTE must be a whole number (0 = no limit)" >&2
        exit 1 ;;
esac
sign_in_limit=$(printf '%s' "$sign_in_limit" | sed 's/^0*//')
sign_in_limit="${sign_in_limit:-0}"
if [ "$sign_in_limit" -eq 0 ]; then
    DSP_SIGN_IN_ZONE="# WEB_SIGN_IN_LIMIT_PER_MINUTE=0: no sign-in limit in the web tier"
    DSP_SIGN_IN_LIMIT="# no sign-in limit (WEB_SIGN_IN_LIMIT_PER_MINUTE=0)"
else
    DSP_SIGN_IN_ZONE="limit_req_zone \$binary_remote_addr zone=dsp_sign_in:10m rate=${sign_in_limit}r/m;"
    DSP_SIGN_IN_LIMIT="limit_req zone=dsp_sign_in burst=${sign_in_limit} nodelay;${nl12}limit_req_status 429;"
fi
export DSP_SIGN_IN_ZONE DSP_SIGN_IN_LIMIT

# Single sign-on requests (/api/auth/sso/: starts, returns from the provider, SAML endpoints) per
# client address a minute, in a burst of as many: WEB_SSO_LIMIT_PER_MINUTE (default 1200; 0 = no
# limit here). Keep it at least twice the API's SSO_START_LIMIT_PER_MINUTE (a sign-on is a start
# and a return, which the API counts apart), so the API, which records refusals in the audit
# trail, normally answers first. Over it the browser is sent to the login page (sso_error=busy).
sso_limit="${WEB_SSO_LIMIT_PER_MINUTE:-1200}"
case "$sso_limit" in
    ''|*[!0-9]*)
        echo "dsp-entrypoint: WEB_SSO_LIMIT_PER_MINUTE must be a whole number (0 = no limit)" >&2
        exit 1 ;;
esac
sso_limit=$(printf '%s' "$sso_limit" | sed 's/^0*//')
sso_limit="${sso_limit:-0}"
if [ "$sso_limit" -eq 0 ]; then
    DSP_SSO_ZONE="# WEB_SSO_LIMIT_PER_MINUTE=0: no single sign-on limit in the web tier"
    DSP_SSO_LIMIT="# no single sign-on limit (WEB_SSO_LIMIT_PER_MINUTE=0)"
else
    DSP_SSO_ZONE="limit_req_zone \$binary_remote_addr zone=dsp_sso:10m rate=${sso_limit}r/m;"
    DSP_SSO_LIMIT="limit_req zone=dsp_sso burst=${sso_limit} nodelay;${nl12}limit_req_status 429;"
fi
export DSP_SSO_ZONE DSP_SSO_LIMIT

# The proxy secret, sent to the API in X-DSP-Proxy-Secret with every request in place of any
# value a client sent: from X509_PROXY_SECRET_FILE (preferred) or X509_PROXY_SECRET. The API
# accepts a forwarded client certificate only with it (X509_SOURCE=header). Empty: the header is
# removed.
if [ -n "${X509_PROXY_SECRET_FILE:-}" ]; then
    if [ ! -r "$X509_PROXY_SECRET_FILE" ]; then
        echo "dsp-entrypoint: cannot read X509_PROXY_SECRET_FILE ($X509_PROXY_SECRET_FILE)" >&2
        exit 1
    fi
    DSP_PROXY_SECRET=$(cat "$X509_PROXY_SECRET_FILE")
else
    DSP_PROXY_SECRET="${X509_PROXY_SECRET:-}"
fi
case "$DSP_PROXY_SECRET" in
    *[![:alnum:]._~+/=-]*)
        echo "dsp-entrypoint: the proxy secret may contain only letters, digits and . _ ~ + / = - (e.g. openssl rand -hex 32)" >&2
        exit 1 ;;
esac

# Client-certificate headers. X509_HEADER is the header the API reads the certificate from
# (default X-SSL-Client-Cert). templates-mtls sets it to the certificate nginx verified. The
# plain-HTTP config removes it from client requests, unless a proxy in front of this one
# terminates TLS, verifies client certificates and always sets that header itself (edge
# termination, X509_EDGE_TERMINATION=true): then it is passed on. X-SSL-Client-Cert is removed
# whenever it is not the header in use.
cert_header="${X509_HEADER:-X-SSL-Client-Cert}"
case "$cert_header" in
    ""|*[![:alnum:]-]*)
        echo "dsp-entrypoint: X509_HEADER must be a header name (letters, digits and -)" >&2
        exit 1 ;;
esac
nl='
        '
# shellcheck disable=SC2089,SC2090 # nginx directives: the quotes are for nginx
clear_default='proxy_set_header X-SSL-Client-Cert "";'
is_default=""
[ "$(printf '%s' "$cert_header" | tr '[:upper:]' '[:lower:]')" = x-ssl-client-cert ] && is_default=1
case "${X509_EDGE_TERMINATION:-false}" in
    true)
        if [ -n "$is_default" ]; then
            DSP_CERT_HEADERS_HTTP="# $cert_header is set by the edge proxy in front of this one: passed on"
        else
            DSP_CERT_HEADERS_HTTP="$clear_default"
        fi ;;
    false)
        DSP_CERT_HEADERS_HTTP="$clear_default"
        [ -n "$is_default" ] || DSP_CERT_HEADERS_HTTP="$DSP_CERT_HEADERS_HTTP${nl}proxy_set_header $cert_header \"\";" ;;
    *)
        echo "dsp-entrypoint: X509_EDGE_TERMINATION must be true or false" >&2
        exit 1 ;;
esac
DSP_CERT_HEADERS_HTTPS="proxy_set_header $cert_header \$dsp_client_cert;"
[ -n "$is_default" ] || DSP_CERT_HEADERS_HTTPS="$DSP_CERT_HEADERS_HTTPS${nl}$clear_default"
# shellcheck disable=SC2090 # see above
export DSP_PROXY_SECRET DSP_CERT_HEADERS_HTTP DSP_CERT_HEADERS_HTTPS

rm -f "$output_dir"/*.conf
found=0
for template in "$template_dir"/*.template; do
    [ -f "$template" ] || continue
    name=$(basename "$template" .template)
    # Owner-only: the rendered config holds the proxy secret.
    # shellcheck disable=SC2016 # the variables envsubst may replace
    (umask 077 && envsubst '${API_URL} ${HTTPS_PORT_SUFFIX} ${NGINX_LOCAL_RESOLVERS} ${DSP_CSP_HEADER} ${DSP_PROXY_SECRET} ${DSP_CERT_HEADERS_HTTP} ${DSP_CERT_HEADERS_HTTPS} ${DSP_FORWARDED_HOST} ${DSP_MAX_BODY_SIZE} ${DSP_REAL_IP} ${DSP_SIGN_IN_ZONE} ${DSP_SIGN_IN_LIMIT} ${DSP_SSO_ZONE} ${DSP_SSO_LIMIT}' \
        < "$template" > "$output_dir/$name")
    echo "dsp-entrypoint: rendered $template -> $output_dir/$name" >&2
    found=1
done
if [ "$found" -eq 0 ]; then
    echo "dsp-entrypoint: no *.template files in $template_dir" >&2
    exit 1
fi

exec "$@"
