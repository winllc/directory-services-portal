#!/usr/bin/env bash
# Manage the Directory Services Portal @VERSION@ deployment in this directory, with Docker or
# Podman (CONTAINER_ENGINE in .env, or in the environment; see engine.sh).
#
#   ./portal.sh up                 start or update (applies .env changes), wait until healthy
#   ./portal.sh down               stop and remove the containers (data is kept)
#   ./portal.sh restart            restart the services
#   ./portal.sh status             containers, health and where to open the portal
#   ./portal.sh logs [service]     follow the logs (api, web or openldap)
#   ./portal.sh backup [--stop] [file]
#                                  archive the portal data (configuration, audit log, results) to
#                                  file, and the license volume (the installation id the license is
#                                  bound to, the installed license) to <file>.license.tar.gz next
#                                  to it; both readable by this user only. --stop stops the API for
#                                  the copy and starts it again: one moment's state, where a copy
#                                  of a portal in use fails when a file changes while it is read
#   ./portal.sh restore [--with-license] <file>
#                                  replace the portal data with a backup (stops the API meanwhile).
#                                  The license volume is replaced too, from the archive next to
#                                  the file, with --with-license, or after a yes to a second
#                                  question that is asked on a terminal only: an answer from a
#                                  pipe (yes | ./portal.sh restore ...) never replaces it
#   ./portal.sh license [--if-missing] <file>
#                                  install an ENS license file: sets ENS_LICENSE in .env, which the
#                                  API installs as it starts (and, without the shared database,
#                                  writes it into the ens-license volume at once); --if-missing only
#                                  sets .env, for install.sh and upgrade.sh
#   ./portal.sh version
set -euo pipefail
cd "$(dirname "$0")"
VERSION="@VERSION@"

say() { printf '\033[1m==>\033[0m %s\n' "$*"; }
die() { printf '\033[31mError:\033[0m %s\n' "$*" >&2; exit 1; }
[ -f .env ] || die "No .env here; run ./install.sh first."
env_value() { sed -n "s/^$1=//p" .env | tail -n 1 | tr -d '"'; }
cmd="${1:-help}"; shift || true
case "$cmd" in
  up|down|restart|status|logs|backup|restore|license)
    # shellcheck source=engine.sh
    . ./engine.sh
    case "$cmd" in up|status) ;; *) ENGINE_QUIET=1 ;; esac
    engine_select ""  # no --engine here: CONTAINER_ENGINE or .env
    ;;
esac
dc() { compose "$@"; }
# The license volume's archive that goes with a data archive: x.tar.gz -> x.license.tar.gz.
license_archive_of() {
  case "$1" in
    *.tar.gz) echo "${1%.tar.gz}.license.tar.gz" ;;
    *) echo "$1.license.tar.gz" ;;
  esac
}

urls() {
  local files; files=":$(env_value COMPOSE_FILE):"
  local host; host="$(env_value WEB_BIND)"
  case "$host" in ""|0.0.0.0|::) host="$(hostname -f 2>/dev/null || hostname)" ;; *:*) host="[$host]" ;; esac
  case "$files" in *:docker-compose.mtls.yml:*) echo "    https://$host:$(env_value HTTPS_PORT)" ;; esac
  case "$files" in *:docker-compose.no-publish.yml:*) ;; *) echo "    http://$host:$(env_value WEB_PORT)" ;; esac
  case "$files" in
    *:docker-compose.mtls.yml:*) ;;
    *:docker-compose.no-publish.yml:*) echo "    (no port published: route your reverse proxy to the web service on port 8080)" ;;
  esac
}

wait_healthy() {
  local id status i
  id="$(engine_service_container api)"
  [ -n "$id" ] || die "The API container did not start; see ./portal.sh logs api"
  for i in $(seq 0 89); do
    if [ $((i % 8)) -eq 0 ]; then status="$(engine_health "$id" run)"; else status="$(engine_health "$id")"; fi
    case "$status" in
      healthy) return 0 ;;
      unhealthy) die "The API is not ready: it can't reach the directory, write its audit log or its data disk is full; see ./portal.sh logs api" ;;
    esac
    sleep 2
  done
  die "The API did not become ready in time (directory, audit log, data disk); see ./portal.sh logs api"
}

case "$cmd" in
  up)
    dc up -d --remove-orphans
    say "Waiting for the API"
    wait_healthy
    say "Directory Services Portal $VERSION is running:"
    urls
    ;;
  down) dc down ;;
  restart) dc restart; wait_healthy; say "Restarted" ;;
  status) dc ps; echo; urls ;;
  logs) dc logs -f --tail=200 "$@" ;;
  backup)
    # --stop: the API is stopped for the copy and started again. --leave-stopped (with --stop,
    # for upgrade.sh): not started again, because the new version starts next.
    stop=""; leave_stopped=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --stop) stop=1 ;;
        --leave-stopped) leave_stopped=1 ;;
        -*) die "Unknown option: $1 (./portal.sh backup [--stop] [file])" ;;
        *) break ;;
      esac
      shift
    done
    [ -z "$leave_stopped" ] || [ -n "$stop" ] || die "--leave-stopped goes with --stop"
    file="${1:-portal-backup-$(date +%Y%m%d-%H%M%S).tar.gz}"
    license_file="$(license_archive_of "$file")"
    # Written to .part files and renamed when complete: a failed backup leaves no archive that
    # looks like one. If it fails with the API stopped here, the API is started again.
    stopped_here=""
    # shellcheck disable=SC2329 # run by the trap
    backup_ended() {
      rm -f "$file.part" "$license_file.part"
      if [ -n "$stopped_here" ]; then
        stopped_here=""
        dc up -d api >/dev/null 2>&1 && echo "The API was started again." >&2 \
          || echo "The API is stopped: start it with ./portal.sh up" >&2
      fi
    }
    trap backup_ended EXIT
    if [ -n "$stop" ] && [ -n "$(engine_service_container api)" ]; then
      say "Stopping the API for the backup"
      dc stop api
      stopped_here=1
    fi
    say "Backing up the portal data to $file"
    # tar's own exit status decides: it reports a file that changed while it was read, and an
    # archive of such a moment is not offered as a backup. Readable by this user only (it holds
    # webhook signing secrets, token hashes and the audit trail).
    if ! (umask 077 && dc run --rm --no-deps -T --entrypoint tar api -cf - -C /data . | gzip > "$file.part"); then
      [ -n "$stop" ] || echo "If tar reported a file that changed as it was read, the API was writing: ./portal.sh backup --stop takes the copy with the API stopped." >&2
      die "The backup failed (above); no archive was written"
    fi
    # The license volume: the installation id a license is bound to, and the installed license.
    if ! (umask 077 && dc run --rm --no-deps -T --entrypoint tar api -cf - -C /var/lib/ens/directory-portal . | gzip > "$license_file.part"); then
      die "The backup of the license volume failed (above); no archive was written"
    fi
    mv -f "$file.part" "$file"
    mv -f "$license_file.part" "$license_file"
    if [ -n "$stopped_here" ] && [ -z "$leave_stopped" ]; then
      dc up -d api
      stopped_here=""
      trap - EXIT
      wait_healthy
    fi
    stopped_here=""
    trap - EXIT
    say "Done ($(du -h "$file" | cut -f1)); the license volume is in $license_file"
    if [ -n "$(env_value DSP_DATABASE_URL)" ]; then
      echo "    The shared database (DSP_DATABASE_URL) is not in these archives: back it up with its own tools (pg_dump)."
    fi
    ;;
  restore)
    with_license=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --with-license) with_license=1 ;;
        -*) die "Unknown option: $1 (./portal.sh restore [--with-license] <backup.tar.gz>)" ;;
        *) break ;;
      esac
      shift
    done
    file="${1:-}"; [ -f "$file" ] || die "Usage: ./portal.sh restore [--with-license] <backup.tar.gz>"
    # Checked before anything is stopped or deleted.
    if ! gzip -t "$file" 2>/dev/null || ! tar -tzf "$file" >/dev/null; then
      die "$file is not a complete backup (gzip-compressed tar); nothing was changed"
    fi
    license_file="$(license_archive_of "$file")"; restore_license=""
    if [ -n "$with_license" ] && [ ! -f "$license_file" ]; then
      die "--with-license: $license_file is not there; nothing was changed"
    fi
    read -r -p "Replace ALL portal data with $file? [y/N] " answer
    [ "$answer" = y ] || [ "$answer" = Y ] || exit 1
    # The license volume's archive, when it is next to the file, is restored only when asked for:
    # with --with-license, or by a yes to a second question. That question is asked on a terminal
    # only, so that a script which answers the first one from a pipe (yes | ./portal.sh restore)
    # replaces the data and nothing else, as it did before the license archive existed.
    if [ -n "$with_license" ]; then
      restore_license=1
    elif [ -f "$license_file" ]; then
      echo "$license_file holds the license volume (this installation's id and the installed license)."
      echo "Restore it on a new host, where the license must find the id it was issued for; going back"
      echo "after an upgrade does not need it."
      if [ -t 0 ]; then
        answer=""
        read -r -p "Replace the license volume with it too? [y/N] " answer || true
        if [ "$answer" = y ] || [ "$answer" = Y ]; then restore_license=1; fi
      else
        echo "It is left alone here: run ./portal.sh restore --with-license $file to replace it too."
      fi
    fi
    # Checked like the first archive, before anything is stopped.
    if [ -n "$restore_license" ]; then
      if ! gzip -t "$license_file" 2>/dev/null || ! tar -tzf "$license_file" >/dev/null; then
        die "$license_file is not a complete archive (gzip-compressed tar); nothing was changed"
      fi
    fi
    dc stop api
    # Extracted into a staging directory in the volume first; the data is replaced only once the
    # whole archive is out, so a failure leaves it as it was.
    # shellcheck disable=SC2016 # expanded by the container's shell
    if ! gzip -dc "$file" | dc run --rm --no-deps -T --entrypoint sh api -c '
        stage=/data/.portal-restore
        rm -rf "$stage" && mkdir "$stage" || exit 1
        tar -xf - -C "$stage" || { rm -rf "$stage"; exit 1; }
        find /data -mindepth 1 -maxdepth 1 ! -name .portal-restore -exec rm -rf {} + \
          && find "$stage" -mindepth 1 -maxdepth 1 -exec mv {} /data/ \; && rmdir "$stage"'; then
      dc up -d api
      die "Could not restore $file (see above); the API was started again"
    fi
    # shellcheck disable=SC2016 # expanded by the container's shell
    if [ -n "$restore_license" ] && ! gzip -dc "$license_file" | dc run --rm --no-deps -T --entrypoint sh api -c '
        dir=/var/lib/ens/directory-portal; stage="$dir/.portal-restore"
        rm -rf "$stage" && mkdir "$stage" || exit 1
        tar -xf - -C "$stage" || { rm -rf "$stage"; exit 1; }
        find "$dir" -mindepth 1 -maxdepth 1 ! -name .portal-restore -exec rm -rf {} + \
          && find "$stage" -mindepth 1 -maxdepth 1 -exec mv {} "$dir"/ \; && rmdir "$stage"'; then
      dc up -d api
      die "The data was restored, but the license volume could not be (see above); the API was started again"
    fi
    dc up -d api
    wait_healthy
    say "Restored $file"
    ;;
  license)
    # The license goes into .env as ENS_LICENSE (the file, base64), which the API installs on its
    # first license check after it starts: when no usable license is installed yet, or when it is a
    # newer revision of the installed one. That works with or without the shared database. With the
    # database (DSP_DATABASE_URL) the license is kept there and the ens-license volume is read only
    # on the first start, so a file copied into the volume afterwards would never be read.
    mode=always
    if [ "${1:-}" = --if-missing ]; then mode=if-missing; shift; fi
    file="${1:-}"; [ -f "$file" ] || die "Usage: ./portal.sh license [--if-missing] <license.lic>"
    if ! grep -q -- '-----BEGIN ENS LICENSE-----' "$file"; then
      [ "$mode" = if-missing ] || die "$file is not an ENS license file (download it from the ENS licensing portal)"
      printf '\033[33mWarning:\033[0m %s is not an ENS license file (an old-format license?); not installed.\n' "$file" >&2
      exit 0
    fi
    value="$(base64 < "$file" | tr -d '\n')"
    if [ "$(env_value ENS_LICENSE)" = "$value" ]; then
      say "$file is already ENS_LICENSE in .env"
    else
      # rewritten in place (cat >), so .env keeps its owner and mode; awk -v is safe for base64
      tmp="$(mktemp .env.XXXXXX)"
      awk -v v="$value" '
        /^ENS_LICENSE=/ { if (!done) print "ENS_LICENSE=" v; done = 1; next }
        { print }
        END { if (!done) { print ""; print "# The ENS license (base64), set by ./portal.sh license."; print "ENS_LICENSE=" v } }
      ' .env > "$tmp"
      cat "$tmp" > .env
      rm -f "$tmp"
      say "Set ENS_LICENSE in .env from $file"
    fi
    # install.sh and upgrade.sh (--if-missing) start the API themselves, or say how
    [ "$mode" = if-missing ] && exit 0
    if [ -z "$(env_value DSP_DATABASE_URL)" ]; then
      # Without the database the license is a file in the volume, read again when it changes: also
      # write it there, so it takes effect now, and replaces a different license already installed.
      # Written by the api image's own user, so the portal can replace it later.
      # shellcheck disable=SC2016 # expanded by the container's shell
      dc run --rm --no-deps -T --entrypoint sh api -c '
        f=/var/lib/ens/directory-portal/license.lic
        cat > "$f.new" && mv -f "$f.new" "$f"' < "$file" || die "Could not install $file"
      say "Installed $file. Check it under Administration > License."
    elif [ -n "$(engine_service_container api)" ]; then
      say "Restarting the API with it"
      dc up -d api
      wait_healthy
      say "The API installs it unless a different usable license, or a newer revision of it, is installed"
      say "already. Check it under Administration > License; upload a different license there."
    else
      say "The API installs it when it starts (./portal.sh up), unless a different usable license, or a newer"
      say "revision of it, is installed already."
    fi
    ;;
  version) echo "$VERSION" ;;
  *) awk 'NR > 1 && !/^#/ { exit } NR > 1 { sub(/^# ?/, ""); print }' "$0" ;;   # the comment at the top of this file
esac
