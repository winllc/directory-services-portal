#!/usr/bin/env bash
# Runs the native package's install.sh through its installation, upgrade and nginx cases, and
# checks what each leaves on the machine. CI runs it (the "bundle" job); it needs no systemd and
# does not start the API: systemctl is replaced by a stand-in that records its calls, and
# "nginx -t" tests a stand-in nginx.conf that loads only /etc/nginx/conf.d, so the result does
# not depend on what else the machine's nginx serves.
#
#   sudo scripts/test-native-install.sh <unpacked native package>
#
# IT INSTALLS AND ERASES THE PORTAL ON THE MACHINE IT RUNS ON (/opt, /etc, /var/lib and
# /var/backups/directory-services-portal, the nginx site and the systemd unit), again and again:
# for a throwaway machine such as a CI runner. It refuses to start where a portal is installed.
# Needs root, Java 21+, nginx with /etc/nginx/conf.d, tar and cmp.
set -u
[ $# = 1 ] && [ -x "$1/install.sh" ] || { echo "usage: sudo $0 <unpacked native package>" >&2; exit 2; }
PKG="$(cd "$1" && pwd)"
PREFIX=/opt/directory-services-portal
ETC=/etc/directory-services-portal
DATA=/var/lib/directory-services-portal
LICENSE_DIR=/var/lib/ens/directory-portal
BACKUPS=/var/backups/directory-services-portal
UNIT=/etc/systemd/system/directory-services-portal.service
CONF=/etc/nginx/conf.d/directory-services-portal.conf
JAR="$PREFIX/api/directory-services-portal.jar"

[ "$(id -u)" = 0 ] || { echo "Run as root: the installer needs it." >&2; exit 2; }
for path in "$PREFIX" "$ETC" "$DATA" "$BACKUPS" "$CONF" "$UNIT"; do
  if [ -e "$path" ]; then
    echo "$path exists: a portal is installed here, and this test would erase it. Use a throwaway machine." >&2
    exit 2
  fi
done
[ -d /etc/nginx/conf.d ] || { echo "/etc/nginx/conf.d is needed (install nginx)." >&2; exit 2; }
real_nginx="$(command -v nginx)" || { echo "nginx is needed." >&2; exit 2; }
mime_types=/etc/nginx/mime.types
[ -f "$mime_types" ] || { echo "$mime_types is needed." >&2; exit 2; }

work="$(mktemp -d)"
# The license directory may be there without a portal (the API was run by hand): it is kept, and
# gets its owner and mode back. The system user dsp, which the installer creates, is left.
license_dir_was=""; [ -e "$LICENSE_DIR" ] && license_dir_was="$(stat -c '%u:%g %a' "$LICENSE_DIR")"
erase() { rm -rf "$PREFIX" "$ETC" "$DATA" "$BACKUPS" "$UNIT" "$CONF"; }  # rm of a link removes the link
cleanup() {
  erase
  if [ -z "$license_dir_was" ]; then
    rm -rf "$LICENSE_DIR"
  else
    chown "${license_dir_was% *}" "$LICENSE_DIR" && chmod "${license_dir_was#* }" "$LICENSE_DIR"
  fi
  rm -rf "$work"
}
trap cleanup EXIT

mkdir -p "$work/bin" "$work/run"
cat > "$work/bin/systemctl" <<STANDIN
#!/bin/sh
echo "\$*" >> "$work/run/systemctl.calls"
STANDIN
cat > "$work/nginx.conf" <<STANDIN
user root;
pid $work/run/nginx.pid;
error_log $work/run/nginx-error.log;
events {}
http {
    include $mime_types;
    access_log off;
    client_body_temp_path $work/run/body;
    proxy_temp_path $work/run/proxy;
    fastcgi_temp_path $work/run/fastcgi;
    uwsgi_temp_path $work/run/uwsgi;
    scgi_temp_path $work/run/scgi;
    include /etc/nginx/conf.d/*.conf;
}
STANDIN
cat > "$work/bin/nginx" <<STANDIN
#!/bin/sh
exec "$real_nginx" -c "$work/nginx.conf" "\$@"
STANDIN
chmod +x "$work/bin/systemctl" "$work/bin/nginx"
export PATH="$work/bin:$PATH"
nginx -t >/dev/null 2>&1 || { echo "The stand-in nginx configuration is refused before anything is installed:" >&2; nginx -t >&2; exit 2; }

passed=0; failed=0; rc=0
check() {  # description, then a command that must succeed
  local what="$1"; shift
  if "$@" >/dev/null 2>&1; then passed=$((passed + 1)); echo "  ok    $what"
  else failed=$((failed + 1)); echo "  FAIL  $what"; fi
}
not() { ! "$@"; }
run() {  # install.sh with these options; its exit status in rc
  : > "$work/run/systemctl.calls"
  (cd "$PKG" && ./install.sh "$@") > "$work/run/install.log" 2>&1
  rc=$?
}
called() { grep -qxF -- "$1" "$work/run/systemctl.calls"; }               # this call was made
first_and_last_call() {
  [ "$(head -n 1 "$work/run/systemctl.calls")" = "$1" ] && [ "$(tail -n 1 "$work/run/systemctl.calls")" = "$2" ]
}
only_calls() { [ "$(tr '\n' ';' < "$work/run/systemctl.calls")" = "$1" ]; }  # exactly these, in this order
set_env() { sed -i "/^#\{0,1\}$1=/d" "$ETC/portal.env"; echo "$1=$2" >> "$ETC/portal.env"; }
site_has() { grep -qF -- "$1" "$CONF"; }
installed_as_previous_version() { erase; run; echo "the version before" > "$JAR"; }
previous_jar_is_kept() { [ "$(cat "$JAR.previous")" = "the version before" ]; }
archive() { find "$BACKUPS" -maxdepth 1 -name 'before-*.tar.gz' 2>/dev/null | head -n 1; }
archive_holds() { tar -tzf "$(archive)" | grep -qx "$1"; }
mode_is() { [ "$(stat -c %a "$2")" = "$1" ]; }

echo "A. A new installation"
erase; run
check "exit 0" test "$rc" = 0
check "nginx accepts the installed site" nginx -t
check "the site takes request headers up to 32 KB" site_has "large_client_header_buffers 4 32k;"
check "nginx is reloaded" called "reload nginx"
cp "$CONF" "$work/run/site.first"

echo "B. Settings in portal.env reach the site"
set_env MAX_BODY_SIZE 20m
set_env ENS_CSP_REPORT_ONLY true
set_env WEB_SIGN_IN_LIMIT_PER_MINUTE 0
set_env WEB_SSO_LIMIT_PER_MINUTE 300
run
check "exit 0" test "$rc" = 0
check "MAX_BODY_SIZE=20m" site_has "client_max_body_size 20m;"
check "ENS_CSP_REPORT_ONLY=true: the policy is only reported" site_has 'add_header Content-Security-Policy-Report-Only "'
check "ENS_CSP_REPORT_ONLY=true: no enforcing header is left" not site_has 'add_header Content-Security-Policy "'
check "WEB_SIGN_IN_LIMIT_PER_MINUTE=0 removes the limit" not site_has "zone=dsp_sign_in"
check "WEB_SSO_LIMIT_PER_MINUTE=300: the rate" site_has "zone=dsp_sso:10m rate=300r/m;"
check "WEB_SSO_LIMIT_PER_MINUTE=300: the burst" site_has "limit_req zone=dsp_sso burst=300 nodelay;"
check "nginx accepts the site" nginx -t
check "the site that was installed is kept" cmp -s "$ETC/nginx-site.previous" "$work/run/site.first"
cp "$CONF" "$work/run/site.good"

echo "C. A site nginx refuses, where one was installed"
set_env NGINX_LISTEN 999.1.1.1:8080
run
check "the exit status is not 0" test "$rc" != 0
check "the site that was installed is back in place" cmp -s "$CONF" "$work/run/site.good"
check "nginx still accepts its configuration" nginx -t
check "nginx is not reloaded" not called "reload nginx"
check "the refused site is kept to look at" grep -q "listen 999.1.1.1:8080;" "$ETC/nginx-site.rejected"

echo "D. A site nginx refuses, where none was installed"
erase; mkdir -p "$ETC"
sed 's/^NGINX_LISTEN=.*/NGINX_LISTEN=999.1.1.1:8080/' "$PKG/portal.env" > "$ETC/portal.env"
run
check "the exit status is not 0" test "$rc" != 0
check "no site is left for nginx to trip over" not test -e "$CONF"
check "nginx still accepts its configuration" nginx -t

echo "E. An upgrade with --start"
installed_as_previous_version
echo "a result" > "$DATA/result.json"
echo "an id" > "$LICENSE_DIR/installation-id.test"
run --start
check "exit 0" test "$rc" = 0
check "the API is stopped first and restarted last" first_and_last_call "stop directory-services-portal" "restart directory-services-portal"
check "an archive is written" test -s "$(archive)"
check "the archive is readable by root only" mode_is 600 "$(archive)"
check "its directory is root only" mode_is 700 "$BACKUPS"
check "the archive holds the data" archive_holds "var/lib/directory-services-portal/result.json"
check "the archive holds the license directory" archive_holds "var/lib/ens/directory-portal/installation-id.test"
check "the archive holds the settings" archive_holds "etc/directory-services-portal/portal.env"
check "the jar that was installed is kept" previous_jar_is_kept
check "the new jar is installed" cmp -s "$PKG/api/directory-services-portal.jar" "$JAR"
rm -f "$LICENSE_DIR/installation-id.test"

echo "F. An upgrade with --start, when the backup cannot be written"
installed_as_previous_version
: > "$BACKUPS"   # a file where the backup directory belongs
run --start
check "the exit status is not 0" test "$rc" != 0
check "the installed jar is not replaced" test "$(cat "$JAR")" = "the version before"
check "the API is stopped, then started again, and nothing else" only_calls "stop directory-services-portal;start directory-services-portal;"

echo "G. An upgrade without --start"
installed_as_previous_version
run
check "exit 0" test "$rc" = 0
check "the API is not stopped" not called "stop directory-services-portal"
check "the API is not started" not called "start directory-services-portal"
check "the API is not restarted" not called "restart directory-services-portal"
check "the jar that was installed is kept" previous_jar_is_kept
check "the output says how to back up first" grep -q "Back the data up first" "$work/run/install.log"

echo "H. The same version again, with --start"
erase; run; run --start
check "exit 0" test "$rc" = 0
check "the API is not stopped for a backup" not called "stop directory-services-portal"
check "no backup is taken" not test -e "$BACKUPS"
check "the API is restarted" called "restart directory-services-portal"
check "no .previous jar" not test -e "$JAR.previous"

echo "I. An option the installer does not know"
erase; run --strat
check "the exit status is not 0" test "$rc" != 0
check "nothing is installed" not test -e "$PREFIX"

echo "J. An upgrade with --start, and a setting the installer refuses"
installed_as_previous_version
set_env MAX_BODY_SIZE lots
run --start
check "the exit status is not 0" test "$rc" != 0
check "the API is never stopped" not called "stop directory-services-portal"
check "the installed jar is not replaced" test "$(cat "$JAR")" = "the version before"
check "no backup is taken" not test -e "$BACKUPS"

echo "K. A portal.env with Windows line ends, and a setting written as the API also reads it"
erase; run
sed -i 's/$/\r/' "$ETC/portal.env"
printf 'ENS_CSP_REPORT_ONLY=TRUE\r\nMAX_BODY_SIZE=20m\r\n' >> "$ETC/portal.env"
run
check "exit 0" test "$rc" = 0
check "MAX_BODY_SIZE=20m is read without the carriage return" site_has "client_max_body_size 20m;"
check "ENS_CSP_REPORT_ONLY=TRUE is read as true" site_has 'add_header Content-Security-Policy-Report-Only "'
check "nginx accepts the site" nginx -t

echo "L. A site changed by hand is kept past the next two runs"
erase; run
echo "# changed by hand" >> "$CONF"
cp "$CONF" "$work/run/site.edited"
run
set_env MAX_BODY_SIZE 20m
run
edited_copy() { find "$ETC" -maxdepth 1 -name 'nginx-site.edited-*' | head -n 1; }
check "a dated copy of it exists" test -n "$(edited_copy)"
check "it is the site as it was changed by hand" cmp -s "$(edited_copy)" "$work/run/site.edited"
check "it is readable by root only" mode_is 600 "$(edited_copy)"
check "the copy from the run before is something else by now" not cmp -s "$ETC/nginx-site.previous" "$work/run/site.edited"
check "a site this installer wrote gets no dated copy" test "$(find "$ETC" -maxdepth 1 -name 'nginx-site.edited-*' | wc -l)" = 1

echo "M. The address the site listens on changes"
erase; run
set_env NGINX_LISTEN 8080
run
check "exit 0" test "$rc" = 0
check "nginx is restarted" called "restart nginx"
check "nginx is not just reloaded (a reload keeps the old address)" not called "reload nginx"
set_env MAX_BODY_SIZE 20m
run
check "another setting changes: a reload is enough" called "reload nginx"
check "and nginx is not restarted" not called "restart nginx"

echo "N. An upgrade with --start, where the data directory is a link and the audit trail is elsewhere"
installed_as_previous_version
mv "$DATA" "$work/data-volume"; ln -s "$work/data-volume" "$DATA"
echo "a result" > "$work/data-volume/result.json"
mkdir -p "$work/audit-volume"; echo "an event" > "$work/audit-volume/2026-12.jsonl"
set_env AUDIT_DIR "$work/audit-volume"
run --start
check "exit 0" test "$rc" = 0
check "the archive holds what the link points to" archive_holds "${work#/}/data-volume/result.json"
check "the archive holds the link" archive_holds "var/lib/directory-services-portal"
check "the archive holds the audit trail (AUDIT_DIR)" archive_holds "${work#/}/audit-volume/2026-12.jsonl"
check "the output names what was archived" grep -q "Archived to .*$work/data-volume" "$work/run/install.log"
rm -f "$DATA"

echo
echo "$passed checks passed, $failed failed."
[ "$failed" = 0 ]
