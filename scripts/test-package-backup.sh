#!/usr/bin/env bash
# Checks the order in which the Docker/Podman package's portal.sh (backup, restore) and
# upgrade.sh stop, copy and start, and what they leave behind when a step fails, without a
# container engine: "docker" is a stand-in that keeps the two volumes as directories, records
# the compose calls, and can be told to fail. The engine itself (images, real volumes, the
# image's tar) is covered by the image job, which runs the package with Docker and Podman.
#
#   scripts/test-package-backup.sh <unpacked docker package>
#
# Works on a copy of the package in a temporary directory; changes nothing else.
set -u
[ $# = 1 ] && [ -f "$1/portal.sh" ] && [ -f "$1/upgrade.sh" ] || { echo "usage: $0 <unpacked docker package>" >&2; exit 2; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cp -a "$1" "$work/pkg"
PKG="$work/pkg"
export FAKE="$work/engine"
mkdir -p "$work/bin"

cat > "$work/bin/docker" <<'STANDIN'
#!/usr/bin/env bash
# A stand-in for docker: $FAKE/data and $FAKE/license are the volumes, $FAKE/api.running says
# the API runs, $FAKE/api.image names the image its container was created from, $FAKE/images
# lists the images on the host, $FAKE/calls lists the calls that change something.
set -u
case "${1:-}" in
  --version) echo "Docker version 27.0.0, a stand-in"; exit 0 ;;
  info) [ "${2:-}" = --format ] && echo json-file; exit 0 ;;
  version) echo 27.0.0; exit 0 ;;
  ps)
    case " $* " in
      *" -a "*) [ -e "$FAKE/api.image" ] && echo 0123456789ab ;;   # the container, running or not
      *) [ -e "$FAKE/api.running" ] && echo 0123456789ab ;;
    esac
    exit 0 ;;
  inspect)
    case "$*" in *Config.Image*) cat "$FAKE/api.image" ;; *) echo healthy ;; esac
    exit 0 ;;
  volume) exit 0 ;;
  image) grep -qxF -- "${3:-}" "$FAKE/images" 2>/dev/null; exit $? ;;   # image inspect <name>
  pull)
    echo "pull $2" >> "$FAKE/calls"
    [ ! -e "$FAKE/pull-fails" ] || { echo "stand-in: the registry does not answer" >&2; exit 1; }
    echo "$2" >> "$FAKE/images"; exit 0 ;;
  compose) shift ;;
  *) echo "stand-in docker: unexpected $*" >&2; exit 64 ;;
esac
while [ $# -gt 0 ]; do case "$1" in -f|-p) shift 2 ;; *) break ;; esac; done
inside() { sed -e "s|/var/lib/ens/directory-portal|$FAKE/license|g" -e "s|/data|$FAKE/data|g" <<<"$1"; }
case "${1:-}" in
  version) echo 2.30.0 ;;
  config) [ ! -e "$FAKE/config-fails" ] ;;
  stop) echo "stop $2" >> "$FAKE/calls"; rm -f "$FAKE/api.running" ;;
  up)
    shift; echo "up $*" >> "$FAKE/calls"
    # The start of the whole portal fails before anything is replaced; "up -d api" still works.
    case " $* " in *" --remove-orphans "*) [ ! -e "$FAKE/up-fails" ] || exit 1 ;; esac
    sed -n 's/^API_IMAGE=//p' .env | tail -n 1 > "$FAKE/api.image"
    [ ! -e "$FAKE/up-fails-late" ] || exit 1            # the new container exists, and fails
    touch "$FAKE/api.running" ;;
  run)
    shift
    while [ $# -gt 0 ] && [ "$1" != --entrypoint ]; do shift; done
    entrypoint="$2"; shift 3   # --entrypoint <program> api
    case "$entrypoint" in
      tar)   # tar -cf - -C <directory> .
        [ ! -e "$FAKE/tar-fails" ] || { echo "tar: stand-in failure" >&2; exit 2; }
        tar -cf - -C "$(inside "$4")" . || exit 2
        # As GNU tar does when a file is written while it reads it: the archive is complete,
        # the exit status is 1.
        if [ -e "$FAKE/api.running" ] && [ -e "$FAKE/in-use" ]; then
          echo "tar: ./audit/audit.jsonl: file changed as we read it" >&2; exit 1
        fi ;;
      sh) sh -c "$(inside "$2")" ;;
      *) echo "stand-in docker: unexpected entrypoint $entrypoint" >&2; exit 64 ;;
    esac ;;
  *) echo "stand-in docker compose: unexpected $*" >&2; exit 64 ;;
esac
STANDIN
chmod +x "$work/bin/docker"
export PATH="$work/bin:$PATH"
unset CONTAINER_ENGINE COMPOSE_FILE COMPOSE_PROJECT_NAME

# upgrade.sh runs install.sh to verify the package and load its images: not what is tested here.
printf '#!/bin/sh\nexit 0\n' > "$PKG/install.sh"

passed=0; failed=0; rc=0
check() {
  local what="$1"; shift
  if "$@" >/dev/null 2>&1; then passed=$((passed + 1)); echo "  ok    $what"
  else failed=$((failed + 1)); echo "  FAIL  $what"; fi
}
not() { ! "$@"; }
fresh() {  # a running portal with something in both volumes, and nothing left from the case before
  rm -rf "$FAKE" "$PKG/backups" "$PKG"/.env* "$work"/out*
  mkdir -p "$FAKE/data/audit" "$FAKE/license"
  echo '{"event":1}' > "$FAKE/data/audit/audit.jsonl"
  echo "id-1" > "$FAKE/license/installation-id"
  touch "$FAKE/api.running"; : > "$FAKE/calls"
  echo "example/api:1" > "$FAKE/api.image"
  printf '%s\n' "$NEW_API" "$NEW_WEB" > "$FAKE/images"   # the package's images are on the host
  printf 'CONTAINER_ENGINE=docker\nAPI_IMAGE=example/api:1\nWEB_IMAGE=example/web:1\nWEB_PORT=8080\n' > "$PKG/.env"
}
portal() { (cd "$PKG" && ./portal.sh "$@") > "$work/out.log" 2>&1; rc=$?; }
upgrade() { (cd "$PKG" && ./upgrade.sh "$@") > "$work/out.log" 2>&1 < /dev/null; rc=$?; }
calls_are() { [ "$(tr '\n' ';' < "$FAKE/calls")" = "$1" ]; }
api_runs() { [ -e "$FAKE/api.running" ]; }
mode_is() { [ "$(stat -c %a "$2")" = "$1" ]; }
holds() { tar -tzf "$1" | grep -qx "$2"; }
no_part_files() { [ -z "$(find "$work" "$PKG" -name '*.part' 2>/dev/null)" ]; }
env_has() { grep -qx "$1" "$PKG/.env"; }
upgrade_archive() { find "$PKG/backups" -name 'pre-upgrade-*.tar.gz' ! -name '*.license.tar.gz' 2>/dev/null | head -n 1; }
B="$work/out.tar.gz"; L="$work/out.license.tar.gz"
NEW_API="$(sed -n 's/^API_IMAGE="\(.*\)"$/\1/p' "$PKG/upgrade.sh")"
NEW_WEB="$(sed -n 's/^WEB_IMAGE="\(.*\)"$/\1/p' "$PKG/upgrade.sh")"
[ -n "$NEW_API" ] && [ -n "$NEW_WEB" ] || { echo "upgrade.sh names no images: is $1 a built package?" >&2; exit 2; }

echo "1. backup of an idle portal"
fresh; portal backup "$B"
check "exit 0" test "$rc" = 0
check "the data archive holds the data" holds "$B" ./audit/audit.jsonl
check "the license archive holds the installation id" holds "$L" ./installation-id
check "both archives are readable by this user only" eval 'mode_is 600 "$B" && mode_is 600 "$L"'
check "the API is neither stopped nor started" calls_are ""

echo "2. backup of a portal in use, without --stop"
fresh; touch "$FAKE/in-use"; portal backup "$B"
check "the exit status is not 0" test "$rc" != 0
check "no archive, and no half of one" eval '[ ! -e "$B" ] && [ ! -e "$L" ] && no_part_files'
check "the message names --stop" grep -q -- "--stop" "$work/out.log"
check "the API is left running" eval 'api_runs && calls_are ""'

echo "3. backup --stop of a portal in use"
fresh; touch "$FAKE/in-use"; portal backup --stop "$B"
check "exit 0" test "$rc" = 0
check "the API is stopped, then started again" calls_are "stop api;up -d api;"
check "both archives are written" eval 'holds "$B" ./audit/audit.jsonl && holds "$L" ./installation-id'

echo "4. backup --stop, and the copy fails"
fresh; touch "$FAKE/tar-fails"; portal backup --stop "$B"
check "the exit status is not 0" test "$rc" != 0
check "the API is started again" eval 'api_runs && calls_are "stop api;up -d api;"'
check "no archive, and no half of one" eval '[ ! -e "$B" ] && [ ! -e "$L" ] && no_part_files'

echo "5. backup --stop --leave-stopped (what upgrade.sh asks for)"
fresh; portal backup --stop --leave-stopped "$B"
check "exit 0" test "$rc" = 0
check "the API is stopped and stays stopped" eval 'not api_runs && calls_are "stop api;"'

echo "6. backup --stop of a portal that is not running"
fresh; rm "$FAKE/api.running"; portal backup --stop "$B"
check "exit 0, nothing stopped and nothing started" eval '[ "$rc" = 0 ] && calls_are "" && not api_runs'

echo "7. restore, with the license archive next to the file"
fresh; portal backup "$B"
echo '{"event":2}' > "$FAKE/data/audit/audit.jsonl"; echo "id-2" > "$FAKE/license/installation-id"
(cd "$PKG" && echo y | ./portal.sh restore "$B") > "$work/out.log" 2>&1; rc=$?
check "exit 0" test "$rc" = 0
check "the data is restored" grep -q '"event":1' "$FAKE/data/audit/audit.jsonl"
check "the license volume is left alone without a second yes" grep -qx "id-2" "$FAKE/license/installation-id"
echo '{"event":2}' > "$FAKE/data/audit/audit.jsonl"
(cd "$PKG" && yes | ./portal.sh restore "$B") > "$work/out.log" 2>&1; rc=$?
check "a yes to everything from a pipe restores the data" eval '[ "$rc" = 0 ] && grep -q "\"event\":1" "$FAKE/data/audit/audit.jsonl"'
check "and still leaves the license volume alone" grep -qx "id-2" "$FAKE/license/installation-id"
check "the output names --with-license" grep -q -- "--with-license" "$work/out.log"
echo '{"event":2}' > "$FAKE/data/audit/audit.jsonl"
(cd "$PKG" && echo y | ./portal.sh restore --with-license "$B") > "$work/out.log" 2>&1; rc=$?
check "with --with-license the license volume is restored too" eval '[ "$rc" = 0 ] && grep -qx "id-1" "$FAKE/license/installation-id" && grep -q "\"event\":1" "$FAKE/data/audit/audit.jsonl"'
check "the API runs again" api_runs
echo "id-2" > "$FAKE/license/installation-id"; rm -f "$L"; : > "$FAKE/calls"
(cd "$PKG" && echo y | ./portal.sh restore --with-license "$B") > "$work/out.log" 2>&1; rc=$?
check "--with-license without the license archive: refused, and nothing is stopped" eval '[ "$rc" != 0 ] && calls_are "" && api_runs'

echo "8. upgrade of a portal in use"
fresh; touch "$FAKE/in-use"; upgrade
check "exit 0" test "$rc" = 0
check "the API is stopped for the copy, and the new version is what starts" calls_are "stop api;up -d --remove-orphans;"
check "the archive is written, in a directory of this user only" eval 'holds "$(upgrade_archive)" ./audit/audit.jsonl && mode_is 700 "$PKG/backups"'
check ".env names the new images" not env_has "API_IMAGE=example/api:1"

echo "9. upgrade, and the new settings are refused after the backup"
fresh; touch "$FAKE/config-fails"; upgrade
check "the exit status is not 0" test "$rc" != 0
check ".env is as it was" env_has "API_IMAGE=example/api:1"
check "the version that was running is started again" eval 'api_runs && calls_are "stop api;up -d api;"'

echo "10. upgrade --no-start"
fresh; upgrade --no-start
check "exit 0" test "$rc" = 0
check "the running version is started again after the copy" eval 'api_runs && calls_are "stop api;up -d api;"'
check ".env names the new images" not env_has "API_IMAGE=example/api:1"

echo "11. upgrade --no-backup"
fresh; upgrade --no-backup
check "exit 0, and the API is not stopped for a copy" eval '[ "$rc" = 0 ] && calls_are "up -d --remove-orphans;" && [ ! -e "$PKG/backups" ]'

echo "12. upgrade, the new images are not on the host and the registry does not answer"
fresh; : > "$FAKE/images"; touch "$FAKE/pull-fails"; upgrade
check "the exit status is not 0" test "$rc" != 0
check "the API is never stopped" eval 'api_runs && calls_are "pull $NEW_API;"'
check ".env is as it was" env_has "API_IMAGE=example/api:1"
check "no backup is taken" not test -e "$PKG/backups"

echo "13. upgrade, the new images are fetched"
fresh; : > "$FAKE/images"; upgrade
check "exit 0" test "$rc" = 0
check "both are fetched before the API is stopped" calls_are "pull $NEW_API;pull $NEW_WEB;stop api;up -d --remove-orphans;"

echo "14. upgrade, and starting fails before the new API is created"
fresh; touch "$FAKE/up-fails"; upgrade
check "the exit status is not 0" test "$rc" != 0
check ".env is as it was" env_has "API_IMAGE=example/api:1"
check "the version that was running is started again" eval 'api_runs && calls_are "stop api;up -d --remove-orphans;up -d api;"'

echo "15. upgrade, and the new API is created but does not come up"
fresh; touch "$FAKE/up-fails-late"; upgrade
check "the exit status is not 0" test "$rc" != 0
check "the version that ran is not started over data the new one may have changed" calls_are "stop api;up -d --remove-orphans;"
check ".env names the new images" env_has "API_IMAGE=$NEW_API"
check "the output names the backup and the .env from before" eval 'grep -q "portal.sh restore backups/pre-upgrade-" "$work/out.log" && grep -q "\.env\.bak-" "$work/out.log"'

echo "16. the whole of the help is printed"
fresh; portal help
check "portal.sh: down to its last line" grep -q "portal.sh version" "$work/out.log"
upgrade --help
check "upgrade.sh: down to its last line" grep -q "Published ports and addresses are kept" "$work/out.log"
check "upgrade.sh --help changes nothing" calls_are ""

echo
echo "$passed checks passed, $failed failed."
[ "$failed" = 0 ]
