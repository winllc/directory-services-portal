#!/usr/bin/env bash
# Installs the Directory Services Portal @VERSION@ on this host without containers:
#   /opt/directory-services-portal            the API jar and the web client
#   /etc/directory-services-portal/portal.env settings (kept if it exists)
#   /etc/directory-services-portal/proxy-secret  X.509 proxy secret (generated if missing), and
#     nginx-proxy-secret.conf, the copy nginx includes
#   /etc/directory-services-portal/ldap-bind-password  the LDAP service account's password (created
#     empty if missing; LDAP_BIND_PASSWORD_FILE in portal.env)
#   /var/lib/directory-services-portal        data (configuration, audit log, results)
#   /var/lib/ens/directory-portal             ENS license, installation id (ENS_LICENSE_* in portal.env)
#   systemd unit directory-services-portal    the API, on 127.0.0.1:3001
#   nginx site directory-services-portal.conf serves the client on NGINX_LISTEN (portal.env; new
#     installs 127.0.0.1:8080, this host only) and proxies /api. Written anew by every run from
#     portal.env; the settings are checked before anything is changed, and a site that was
#     changed by hand is kept as /etc/directory-services-portal/nginx-site.edited-<time>
# Requires root, Java 21+ and systemd; nginx is configured if installed.
#
#   sudo ./install.sh [--start] [--no-backup]
#
# --start (re)starts the API when everything is in place. On an upgrade (another version is
# installed) that makes the new version run at once, so the API is stopped first and its data,
# license directory and settings are archived to /var/backups/directory-services-portal
# (--no-backup skips that), with any directory portal.env moves them to (DATA_DIR, AUDIT_DIR,
# ENS_LICENSE_*). Without --start nothing is restarted: the new version runs from the next
# restart, and the backup is yours to take before it.
set -euo pipefail
cd "$(dirname "$0")"
VERSION="@VERSION@"
PREFIX=/opt/directory-services-portal
ETC=/etc/directory-services-portal
DATA=/var/lib/directory-services-portal
LICENSE_DIR=/var/lib/ens/directory-portal

say() { printf '\033[1m==>\033[0m %s\n' "$*"; }
die() { printf '\033[31mError:\033[0m %s\n' "$*" >&2; exit 1; }
start=""; no_backup=""
for arg in "$@"; do
  case "$arg" in
    --start) start=1 ;;
    --no-backup) no_backup=1 ;;
    *) die "Unknown option $arg (sudo ./install.sh [--start] [--no-backup])" ;;
  esac
done

[ "$(id -u)" = 0 ] || die "Run as root (sudo ./install.sh)."
command -v systemctl >/dev/null || die "systemd is required."
JAVA="$(command -v java || true)"
[ -n "$JAVA" ] || die "Java 21 or later is required (e.g. dnf install java-21-openjdk-headless)."
# Keep the stable link (e.g. /usr/bin/java via alternatives) so Java updates don't break the unit.
major="$("$JAVA" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n1)"
[ "${major:-0}" -ge 21 ] || die "Java 21 or later is required (found $("$JAVA" -version 2>&1 | head -n1))."

if [ -f SHA256SUMS ]; then
  say "Verifying package checksums"
  sha256sum --quiet -c SHA256SUMS || die "Checksum mismatch: the package is damaged."
fi

stopped=""; swapped=""; backup_file=""; archived=""; site=""
# Stopped here for the backup, and this run ends early (the backup cannot be written, a full
# disk): the API is started again, so that an error in this script is not an outage as well.
# Which version that is depends on how far the run came, and the message says so.
restart_if_stopped() {
  [ -z "$site" ] || rm -f "$site"
  [ -n "$stopped" ] || return 0
  stopped=""
  if systemctl start directory-services-portal; then
    if [ -n "$swapped" ]; then
      echo "The API was started again, and it is the new version ($VERSION): its jar was in place when this run" >&2
      echo "ended early. The rest of the installation is not done: fix what is reported above and run install.sh again." >&2
    else
      echo "The API, stopped for the backup, was started again (journalctl -u directory-services-portal)." >&2
    fi
  else
    echo "The API was stopped for the backup and did not start again: systemctl status directory-services-portal" >&2
  fi
}
trap restart_if_stopped EXIT

# The settings this run reads: the installed portal.env, or the packaged one on a first install.
# A file saved with Windows line ends is read as systemd reads it (the carriage return is not
# part of a value).
env_file="$ETC/portal.env"; [ -f "$env_file" ] || env_file="$PWD/portal.env"
setting() { sed -n "s/^$1=//p" "$env_file" | tail -n 1 | tr -d '"'"'"' \r'; }

# The nginx site is made here, from the packaged file and the settings in portal.env, before
# anything on the machine is changed: a setting this script refuses ends the run now, with the
# installed version untouched and running. It replaces the installed site further down, only if
# nginx accepts it. Every run writes it anew: what the site should do differently belongs in
# portal.env (the settings below), not in the file.
listen=""
if command -v nginx >/dev/null; then
  site="$(mktemp)"
  cp nginx/directory-services-portal.conf "$site"
  # PUBLIC_HOST in portal.env: the host[:port] users open, sent to the API as X-Forwarded-Host
  # (redirect URIs and the SAML entity id) instead of the client's Host header.
  public_host="$(setting PUBLIC_HOST)"
  case "$public_host" in
    "") ;;
    *[!A-Za-z0-9.:-]*) say "PUBLIC_HOST in $env_file must be a host name with an optional :port; ignored" ;;
    *) sed -i "s|proxy_set_header X-Forwarded-Host \"\$http_host\";|proxy_set_header X-Forwarded-Host \"$public_host\";|" "$site"
       say "nginx sends X-Forwarded-Host $public_host (PUBLIC_HOST)" ;;
  esac
  # WEB_TRUSTED_PROXIES in portal.env: proxies in front of nginx (a TLS proxy on this host:
  # 127.0.0.1) whose X-Forwarded-For names the client, for the API's per-address limits.
  read -ra proxies <<<"$(sed -n 's/^WEB_TRUSTED_PROXIES=//p' "$env_file" | tail -n 1 | tr -d '"'"'"'\r' | tr ',' ' ')"
  real_ip=""
  proxy_re='^[0-9A-Fa-f.:]+(/[0-9]{1,3})?$'
  for proxy in "${proxies[@]}"; do
    if [[ "$proxy" =~ $proxy_re && "$proxy" != */0 ]]; then
      real_ip+="set_real_ip_from $proxy; "
    else
      say "WEB_TRUSTED_PROXIES in $env_file: $proxy is not an address or CIDR of a proxy; ignored"
    fi
  done
  if [ -n "$real_ip" ]; then
    sed -i "s|# WEB_TRUSTED_PROXIES in portal.env: none (install.sh writes them here)|${real_ip}real_ip_header X-Forwarded-For; real_ip_recursive on;|" "$site"
    say "nginx takes the client address from X-Forwarded-For when the connection comes from: ${real_ip//set_real_ip_from /}(WEB_TRUSTED_PROXIES)"
  fi
  # NGINX_LISTEN in portal.env: where the site listens (plain HTTP). New installs: this host only.
  # A portal.env from an earlier release has none: every interface on 8080, as it was.
  listen="$(setting NGINX_LISTEN)"
  listen_re='^(([0-9]{1,3}[.]){3}[0-9]{1,3}:|[[][0-9A-Fa-f:]+[]]:)?[0-9]{1,5}$'
  if [ -z "$listen" ]; then
    listen=8080
    say "$env_file has no NGINX_LISTEN (an earlier release): nginx keeps listening on every interface (8080)"
  elif ! [[ "$listen" =~ $listen_re ]]; then
    die "NGINX_LISTEN in $env_file must be PORT, ADDRESS:PORT or [IPv6]:PORT (e.g. 127.0.0.1:8080)"
  fi
  sed -i "s|^\([[:space:]]*\)listen 8080;|\1listen $listen;|" "$site"
  # MAX_BODY_SIZE in portal.env: the largest upload nginx passes on (raise it with
  # IMPORT_MAX_BYTES). The packaged site has 5m.
  body="$(setting MAX_BODY_SIZE)"
  body_re='^[0-9]+[kKmM]?$'
  if [ -n "$body" ] && [ "$body" != 5m ]; then
    [[ "$body" =~ $body_re ]] || die "MAX_BODY_SIZE in $env_file must be a size such as 5m, 10m or 5242880"
    sed -i "s|^\([[:space:]]*\)client_max_body_size 5m;|\1client_max_body_size $body;|" "$site"
    grep -q "client_max_body_size $body;" "$site" || die "The packaged nginx site has no client_max_body_size line to set"
    say "nginx accepts uploads up to $body (MAX_BODY_SIZE)"
  fi
  # ENS_CSP_REPORT_ONLY in portal.env: the page's Content-Security-Policy is only reported, as
  # the API's is with the same setting.
  # Read as the API reads it: true, on, yes or 1, and false, off, no or 0, in any case.
  case "$(setting ENS_CSP_REPORT_ONLY | tr '[:upper:]' '[:lower:]')" in
    ""|false|off|no|0) ;;
    true|on|yes|1) sed -i 's|^\([[:space:]]*\)add_header Content-Security-Policy "|\1add_header Content-Security-Policy-Report-Only "|' "$site"
          grep -q 'add_header Content-Security-Policy-Report-Only "' "$site" || die "The packaged nginx site has no Content-Security-Policy header to change"
          say "nginx only reports the Content-Security-Policy (ENS_CSP_REPORT_ONLY=true): turn it off again once the page is fixed" ;;
    *) die "ENS_CSP_REPORT_ONLY in $env_file must be true or false" ;;
  esac
  # WEB_SIGN_IN_LIMIT_PER_MINUTE and WEB_SSO_LIMIT_PER_MINUTE in portal.env: requests per client
  # address a minute that nginx passes to the API, in a burst of as many; 0 = no limit here.
  limit() {  # setting, zone, the packaged value
    local value
    value="$(setting "$1")"
    [ -n "$value" ] || return 0
    [[ "$value" =~ ^[0-9]+$ ]] || die "$1 in $env_file must be a whole number (0 = no limit)"
    value="$((10#$value))"
    [ "$value" != "$3" ] || return 0
    if [ "$value" = 0 ]; then
      sed -i -e "s|^limit_req_zone \$dsp_client_network zone=$2:10m rate=${3}r/m;|# $1=0: no such limit in nginx|" \
             -e "s|limit_req zone=$2 burst=$3 nodelay; limit_req_status 429;|# no limit here ($1=0)|" "$site"
      ! grep -q "zone=$2" "$site" || die "The packaged nginx site's $2 limit could not be removed"
    else
      sed -i -e "s|zone=$2:10m rate=${3}r/m;|zone=$2:10m rate=${value}r/m;|" \
             -e "s|limit_req zone=$2 burst=$3 nodelay;|limit_req zone=$2 burst=$value nodelay;|" "$site"
      grep -q "zone=$2:10m rate=${value}r/m;" "$site" && grep -q "limit_req zone=$2 burst=$value nodelay;" "$site" \
        || die "The packaged nginx site's $2 limit could not be set"
    fi
    say "nginx passes $value requests a minute per address for $1"
  }
  limit WEB_SIGN_IN_LIMIT_PER_MINUTE dsp_sign_in 60
  limit WEB_SSO_LIMIT_PER_MINUTE dsp_sso 1200
fi

id dsp >/dev/null 2>&1 || { say "Creating system user dsp"; useradd --system --home-dir "$DATA" --shell /sbin/nologin dsp; }

# An upgrade: another API than this package's is installed. With --start the new version runs
# at once, so its data is archived first, with the API stopped (a copy taken while it writes is
# not one moment's state). If the archive cannot be written, nothing has been changed yet and
# the installed version is started again.
upgrade=""
if [ -f "$PREFIX/api/directory-services-portal.jar" ] \
    && ! cmp -s api/directory-services-portal.jar "$PREFIX/api/directory-services-portal.jar"; then
  upgrade=1
fi
if [ -n "$upgrade" ] && [ -n "$start" ] && [ -z "$no_backup" ]; then
  backup_dir=/var/backups/directory-services-portal
  backup_file="$backup_dir/before-$VERSION-$(date +%Y%m%d-%H%M%S).tar.gz"
  say "Stopping the API and backing up its data to $backup_file"
  systemctl stop directory-services-portal
  stopped=1
  # What the archive must hold: the three directories, wherever each really is (one of them may
  # be a link to another volume, of which tar would store the link alone), and the directories
  # portal.env moves the data, the audit trail or the license to.
  paths=()
  add_path() {  # an absolute path that exists and what a link at its top points to, each once
    local candidate known inside
    case "$1" in /*) ;; *) return 0 ;; esac
    [ -e "$1" ] || return 0
    for candidate in "$1" "$(readlink -f "$1")"; do
      inside=""
      for known in ${paths[@]+"${paths[@]}"}; do
        case "${candidate#/}/" in "$known"/*) inside=1 ;; esac
      done
      [ -n "$inside" ] || paths+=("${candidate#/}")
    done
  }
  path_setting() { sed -n "s/^$1=//p" "$env_file" | tail -n 1 | tr -d '"'"'"'\r'; }
  license_file="$(path_setting ENS_LICENSE_FILE)"
  for path in "$DATA" "$LICENSE_DIR" "$ETC" "$(path_setting DATA_DIR)" "$(path_setting AUDIT_DIR)" \
      "$(path_setting ENS_LICENSE_STATE_DIR)" "${license_file:+$(dirname "$license_file")}"; do
    add_path "$path"
  done
  archived="$(printf '/%s ' "${paths[@]}")"
  if ! (umask 077 && install -d -m 700 "$backup_dir" \
        && tar -C / -czf "$backup_file.part" "${paths[@]}" && mv -f "$backup_file.part" "$backup_file"); then
    rm -f "$backup_file.part"
    die "The backup could not be written; nothing was changed. Free space under $backup_dir, or take a backup yourself and run with --no-backup."
  fi
  if [ -f "$ETC/portal.env" ] && grep -q '^DSP_DATABASE_URL=.' "$ETC/portal.env"; then
    say "Note: the shared database (DSP_DATABASE_URL) is not in that archive: back it up with the database's own tools"
  fi
fi

say "Installing to $PREFIX"
install -d -m 755 "$PREFIX/api" "$PREFIX/web"
if [ -n "$upgrade" ]; then
  # The API that was installed, for a way back (README, Upgrade).
  cp -p "$PREFIX/api/directory-services-portal.jar" "$PREFIX/api/directory-services-portal.jar.previous"
fi
# In one step: a copy that fails half-way (a full disk) must not leave half a jar to start.
install -m 644 api/directory-services-portal.jar "$PREFIX/api/directory-services-portal.jar.new"
mv -f "$PREFIX/api/directory-services-portal.jar.new" "$PREFIX/api/directory-services-portal.jar"
[ -z "$upgrade" ] || swapped=1
rm -rf "$PREFIX/web.new" && cp -r web "$PREFIX/web.new" && rm -rf "$PREFIX/web" && mv "$PREFIX/web.new" "$PREFIX/web"
chmod -R a+rX "$PREFIX"
install -d -m 750 -o dsp -g dsp "$DATA"
# The license screen writes the license here; it also keeps the installation id. Keep it.
install -d -m 755 /var/lib/ens
install -d -m 750 -o dsp -g dsp "$LICENSE_DIR"
install -d -m 750 -o root -g dsp "$ETC"
if [ -f "$ETC/portal.env" ]; then
  say "Keeping $ETC/portal.env"
  # Earlier releases read a read-only license from /etc; the license now lives in $LICENSE_DIR.
  if grep -q "^ENS_LICENSE_FILE=$ETC/license.lic\$" "$ETC/portal.env"; then
    sed -i "s|^ENS_LICENSE_FILE=$ETC/license.lic\$|ENS_LICENSE_FILE=$LICENSE_DIR/license.lic|" "$ETC/portal.env"
    say "Set ENS_LICENSE_FILE=$LICENSE_DIR/license.lic in $ETC/portal.env"
  fi
else
  install -m 640 -o root -g dsp portal.env "$ETC/portal.env"
  say "Wrote $ETC/portal.env"
  # The key webhook signing secrets are stored encrypted with (DSP_SECRETS_KEY_FILE in the new
  # portal.env): generated for a new installation only, never replaced (a key must not change
  # under stored secrets). An upgraded portal.env without the setting keeps storing them as before.
  if [ ! -s "$ETC/secrets-key" ]; then
    (umask 077 && head -c 32 /dev/urandom | base64 | tr -d '\n' > "$ETC/secrets-key")
    say "Generated the secrets key ($ETC/secrets-key): keep a copy with your backups"
  fi
fi
if [ -e "$ETC/secrets-key" ]; then chown root:dsp "$ETC/secrets-key" && chmod 640 "$ETC/secrets-key"; fi
if ! grep -q '^DSP_SECRETS_KEY\(_FILE\)\{0,1\}=.' "$ETC/portal.env"; then
  say "Note: $ETC/portal.env sets no DSP_SECRETS_KEY_FILE, so webhook signing secrets are stored unencrypted. To"
  say "      encrypt them: (umask 077; openssl rand -base64 32 > $ETC/secrets-key), chgrp dsp it, chmod 640, add"
  say "      DSP_SECRETS_KEY_FILE=$ETC/secrets-key to portal.env and restart."
fi

# The X.509 proxy secret: nginx sends it to the API with every request (X-DSP-Proxy-Secret), and
# the API accepts a forwarded client certificate only with it (X509_SOURCE=header). The API reads
# $ETC/proxy-secret (X509_PROXY_SECRET_FILE, set in the unit; root and dsp only). nginx, whose
# master process reads its configuration as root, includes $ETC/nginx-proxy-secret.conf (root
# only), rewritten from it on every run. Generated once; to change it, write a new value to
# $ETC/proxy-secret and run this again.
if [ ! -s "$ETC/proxy-secret" ]; then
  (umask 077 && head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$ETC/proxy-secret")
  say "Generated the X.509 proxy secret ($ETC/proxy-secret)"
fi
chown root:dsp "$ETC/proxy-secret" && chmod 640 "$ETC/proxy-secret"
proxy_secret="$(sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' "$ETC/proxy-secret")"
secret_re='^[[:alnum:]._~+/=-]{32,}$'
[[ "$proxy_secret" =~ $secret_re ]] \
  || die "$ETC/proxy-secret must hold one value of at least 32 letters, digits or . _ ~ + / = - (e.g. openssl rand -hex 32)."
(umask 077 && printf '# Written by install.sh from %s: the X.509 proxy secret, sent to the API.\nproxy_set_header X-DSP-Proxy-Secret "%s";\n' \
  "$ETC/proxy-secret" "$proxy_secret" > "$ETC/nginx-proxy-secret.conf")
chown root:root "$ETC/nginx-proxy-secret.conf" && chmod 600 "$ETC/nginx-proxy-secret.conf"

# The LDAP service account's password (LDAP_BIND_PASSWORD_FILE): root and dsp only, never
# overwritten. An upgraded portal.env that still sets LDAP_BIND_PASSWORD keeps working.
if [ ! -e "$ETC/ldap-bind-password" ]; then
  (umask 077 && : > "$ETC/ldap-bind-password")
  say "Created $ETC/ldap-bind-password (empty): write the LDAP service account's password into it"
fi
chown root:dsp "$ETC/ldap-bind-password" && chmod 640 "$ETC/ldap-bind-password"

install -d /etc/systemd/system
sed "s|@JAVA@|$JAVA|" directory-services-portal.service > /etc/systemd/system/directory-services-portal.service
systemctl daemon-reload
systemctl enable directory-services-portal >/dev/null

nginx_rejected=""
if command -v nginx >/dev/null; then
  conf=/etc/nginx/conf.d/directory-services-portal.conf
  [ -d /etc/nginx/conf.d ] || conf=/etc/nginx/sites-enabled/directory-services-portal.conf

  # Put it in place. The site that was installed is kept (outside nginx's directories: Debian's
  # sites-enabled loads every file in it) and comes back if nginx refuses the new one, so a
  # site nginx cannot load is never left for the next reload or restart of nginx to trip over.
  previous=""; edited=""
  if [ -f "$conf" ]; then
    if cmp -s "$conf" "$site"; then
      previous=same
    else
      # A site this script did not write (it was changed by hand, or comes from a release whose
      # installer left the site alone) also gets a dated copy, which no later run overwrites:
      # nginx-site.previous is replaced by every run that changes the site.
      if ! cmp -s "$conf" "$ETC/nginx-site.generated" 2>/dev/null; then
        for copy in "$ETC"/nginx-site.edited-*; do
          if [ -f "$copy" ] && cmp -s "$conf" "$copy"; then edited="$copy"; fi
        done
        if [ -z "$edited" ]; then
          edited="$ETC/nginx-site.edited-$(date +%Y%m%d-%H%M%S)"
          install -m 600 "$conf" "$edited"
        fi
      fi
      install -m 600 "$conf" "$ETC/nginx-site.previous"
      previous=kept
    fi
  fi
  listens() { sed -n 's/^[[:space:]]*listen[[:space:]]\{1,\}\([^;]*\);.*/\1/p' "$1" | tr '\n' ' '; }
  listened=""; [ "$previous" != kept ] || listened="$(listens "$conf")"
  install -m 644 "$site" "$conf"
  if nginx_out="$(nginx -t 2>&1)"; then
    install -m 600 "$site" "$ETC/nginx-site.generated"
    rm -f "$site" "$ETC/nginx-site.rejected"
    if [ "$previous" = kept ]; then
      say "The nginx site was replaced; the one that was installed is kept as $ETC/nginx-site.previous"
      echo "    (settings come from portal.env on every run; anything else changed by hand in the old file must be done again)"
      if [ -n "$edited" ]; then
        echo "    It was not written by this installer as it stood (changed by hand, or from an earlier release):"
        echo "    it is also kept as $edited, which later runs leave alone."
      fi
    fi
    # A reload cannot move a listening address (every interface to one address, or back): nginx
    # fails to bind the new one while the old is open, keeps running the old configuration, and
    # the reload still reports success. Where the address changed, nginx is restarted.
    if [ -n "$listened" ] && [ "$listened" != "$(listens "$conf")" ] && systemctl is-active --quiet nginx; then
      systemctl restart nginx
      say "nginx was restarted, not reloaded: the address the site listens on changed (${listened% } to $listen)"
    else
      systemctl reload nginx 2>/dev/null || say "nginx is not running: start it (systemctl enable --now nginx)"
    fi
    say "nginx serves the portal on $listen ($conf)"
    case "$listen" in
      127.*|"[::1]":*) echo "    This host only: put a TLS proxy on this host in front of it and set ENS_COOKIE_SECURE=true in portal.env." ;;
      *) echo "    Warning: plain HTTP on $listen is reachable from the network: passwords and session cookies cross it in clear."
         echo "             Terminate TLS in nginx or a proxy in front (and set ENS_COOKIE_SECURE=true in portal.env), or set"
         echo "             NGINX_LISTEN=127.0.0.1:8080 in portal.env and run install.sh again." ;;
    esac
  else
    nginx_rejected=1
    install -m 600 "$site" "$ETC/nginx-site.rejected"
    rm -f "$site"
    case "$previous" in
      kept) install -m 644 "$ETC/nginx-site.previous" "$conf" ;;
      "") rm -f "$conf" ;;
    esac
    printf '%s\n' "$nginx_out" >&2
    printf '\033[31mError:\033[0m nginx does not accept its configuration with the new site (above).\n' >&2
    case "$previous" in
      kept) echo "    The site that was installed before is back in place, and nginx was not reloaded." >&2 ;;
      same) echo "    The site is the one that was already installed; nginx was not reloaded." >&2 ;;
      *) echo "    No site was installed, so that nginx keeps loading its other sites." >&2 ;;
    esac
    echo "    The refused site is $ETC/nginx-site.rejected. Fix what nginx reports and run install.sh again." >&2
  fi
  if command -v getenforce >/dev/null && [ "$(getenforce)" = Enforcing ]; then
    echo "    SELinux: allow nginx to reach the API with: setsebool -P httpd_can_network_connect 1"
  fi
else
  say "nginx is not installed: serve $PREFIX/web with your web server and proxy /api to 127.0.0.1:3001 (example: nginx/directory-services-portal.conf)"
  echo "    It must also send X-DSP-Proxy-Secret with the value in $ETC/proxy-secret: the API takes the client's"
  echo "    address from X-Forwarded-For (and, for X.509 sign-in, the certificate header) only with it. Or set"
  echo "    API_TRUSTED_PROXIES=127.0.0.1/32;::1/128 in portal.env, which trusts every process on this host."
fi
if grep -q '^X509_SOURCE=header' "$ETC/portal.env"; then
  echo "    X.509 sign-in through nginx: the location that proxies /api in your HTTPS server must"
  echo "    include $ETC/nginx-proxy-secret.conf, and portal.env must set X509_TRUSTED_CA_FILE;"
  echo "    the API refuses forwarded certificates without the one and does not start without the other."
fi

echo
say "Directory Services Portal $VERSION is installed."
echo "    Edit $ETC/portal.env (LDAP connection, administrators) and put the service account's password in"
echo "    $ETC/ldap-bind-password (printf '%s' 'the-password' > $ETC/ldap-bind-password), then:"
if [ ! -f "$LICENSE_DIR/license.lic" ]; then
  echo "    License: sign in as an administrator and upload your ENS license under Administration > License"
  echo "             (/admin/license), or: install -m 640 -o dsp -g dsp <your.lic> $LICENSE_DIR/license.lic"
  echo "             (with DSP_DATABASE_URL, before the first start only; then set ENS_LICENSE in portal.env)"
  echo "             Until then only sign-in and the license screen work."
fi
[ -f "$ETC/license.lic" ] && echo "    Note: $ETC/license.lic (the old license format) is no longer used; ENS portal licenses replace it."
echo "    systemctl restart directory-services-portal && journalctl -u directory-services-portal -f"
if [ -n "$upgrade" ]; then
  echo
  echo "    Upgrade: the API that was installed is kept as $PREFIX/api/directory-services-portal.jar.previous."
  if [ -n "$backup_file" ]; then
    echo "    Archived to $backup_file (root only): ${archived% }"
    echo "    (a link below the top of one of these is stored as a link, not what it points to)."
  elif [ -z "$start" ]; then
    echo "    The new version runs from the next restart. Back the data up first, with the API stopped:"
    echo "      systemctl stop directory-services-portal"
    echo "      (umask 077; tar -C / -czf /root/dsp-before-$VERSION.tar.gz ${DATA#/} ${LICENSE_DIR#/} ${ETC#/})"
  else
    echo "    No backup was taken (--no-backup)."
  fi
  echo "    To go back: stop the API, move the .previous jar back over the jar, restore the archive"
  echo "    (tar -C / -xzf ...: a newer version may have changed the data), and start the API."
fi
if [ -n "$start" ]; then
  systemctl restart directory-services-portal
  stopped=""
fi
if [ -n "$nginx_rejected" ]; then
  die "The API is installed, but nginx refused the portal's site (see above): the portal is not served through nginx until that is fixed."
fi
