#!/usr/bin/env bash
# Upgrades a Directory Services Portal deployment to @VERSION@ (this package): loads the new
# images, points .env at them and restarts. Settings (.env), license/, certs/, the data volume
# and the license volume (ens-license: the installed license and this installation's id) are kept.
#
#   ./upgrade.sh [PREVIOUS-DIR] [options]
#     PREVIOUS-DIR   the unpacked package of the running version: its .env, license/ and certs/
#                    are copied here first (nothing that already exists here is overwritten)
#     --no-backup    don't back up the portal data before upgrading (the backup stops the API
#                    for the copy, so the portal is down a little longer than without it)
#     --no-start     prepare everything but don't restart the portal
#     --skip-verify  don't check SHA256SUMS
#     --engine ENGINE  docker or podman; default: CONTAINER_ENGINE in .env (an .env from a package
#                    before Podman support: docker). Published ports and addresses are kept.
set -euo pipefail
cd "$(dirname "$0")"

VERSION="@VERSION@"
API_IMAGE="@API_IMAGE@"
WEB_IMAGE="@WEB_IMAGE@"
OPENLDAP_IMAGE="@OPENLDAP_IMAGE@"

say() { printf '\033[1m==>\033[0m %s\n' "$*"; }
die() { printf '\033[31mError:\033[0m %s\n' "$*" >&2; exit 1; }

prev=""; backup=1; start=1; install_args=(); engine=""
while [ $# -gt 0 ]; do
  case "$1" in
    --no-backup) backup="" ;;
    --no-start) start="" ;;
    --skip-verify) install_args+=(--skip-verify) ;;
    --engine) [ -n "${2:-}" ] || die "--engine needs docker or podman"; install_args+=(--engine "$2"); engine="$2"; shift ;;
    -h|--help) awk 'NR > 1 && !/^#/ { exit } NR > 1 { sub(/^# ?/, ""); print }' "$0"; exit 0 ;;   # the comment at the top
    -*) die "Unknown option: $1 (see --help)" ;;
    *) [ -z "$prev" ] || die "Only one previous directory"; prev="$1" ;;
  esac
  shift
done

# --- Carry the settings over from the previous package ------------------------------
if [ -n "$prev" ]; then
  [ -f "$prev/.env" ] || die "$prev/.env not found (is $prev the directory of the running portal?)"
  [ "$(cd "$prev" && pwd)" != "$(pwd)" ] || die "$prev is this directory"
  if [ -f .env ]; then say ".env already exists here; keeping it"
  else cp -p "$prev/.env" .env; say "Copied .env from $prev"; fi
  for d in license certs; do
    if [ -d "$prev/$d" ]; then
      mkdir -p "$d"
      for f in "$prev/$d"/*; do
        [ -e "$f" ] || continue
        [ -e "$d/$(basename "$f")" ] || cp -pR "$f" "$d/"
      done
    fi
  done
fi
[ -f .env ] || die "No .env here. Run ./upgrade.sh <directory of the running version>, or ./install.sh for a first install."

# Verify the package and load its images (install.sh keeps the existing .env, adding the X.509
# proxy secret if it has none, and updates an .env from before Podman support: same ports).
./install.sh --no-license ${install_args[@]+"${install_args[@]}"} >/dev/null

# shellcheck source=engine.sh
. ./engine.sh
engine_select "$engine"

env_value() { sed -n "s/^$1=//p" .env | tail -n 1 | tr -d '"'; }
setenv() { # setenv KEY VALUE: replace (or add) the KEY= line in .env
  if grep -q "^$1=" .env; then sed -i.tmp "s|^$1=.*|$1=$2|" .env && rm -f .env.tmp
  else echo "$1=$2" >> .env; fi
}

# --- The new images, before anything is stopped -------------------------------------
# A package without images (they come from a registry) has loaded nothing above. They are
# fetched now, while the running version still runs: a registry that cannot be reached must end
# this run here, not after the API was stopped for the backup.
if [ -n "$start" ]; then
  for image in "$API_IMAGE" "$WEB_IMAGE"; do
    if ! "$ENGINE" image inspect "$image" >/dev/null 2>&1; then
      say "Fetching $image"
      "$ENGINE" pull "$image" >/dev/null \
        || die "$image is not on this host and could not be fetched; nothing was changed. Check the registry (or its login), or use the package that carries the images."
    fi
  done
fi

# --- Back up the data with the running version ------------------------------------
project="$(env_value COMPOSE_PROJECT_NAME)"; project="${project:-directory-services-portal}"
if [ -n "$(env_value DSP_DATABASE_URL)" ]; then
  # The volume backup below has none of it, and the new version may migrate it as it starts.
  printf '\033[33mWarning:\033[0m %s\n%s\n%s\n' "DSP_DATABASE_URL is set: the configuration, license state and sessions are in that" \
    "         database, which this upgrade does not back up, and the new version may update its tables as it" \
    "         starts. Back it up first (pg_dump); to go back, restore it together with the data backup." >&2
  if [ -t 0 ]; then
    read -r -p "Is the database backed up? Continue the upgrade? [y/N] " answer
    [ "$answer" = y ] || [ "$answer" = Y ] || die "Stopped before the images were switched. Back up the database and run ./upgrade.sh again."
  fi
fi
# The API is stopped for the copy: it is about to be replaced anyway, and a copy of a directory
# the API writes to is either refused by tar (a file changed while it was read) or not one
# moment's state. From here until the new version starts the portal is down; if this script ends
# before that, .env goes back to what it was and the version that was running is started again.
api_stopped=""; env_bak=""; backup_file=""
# shellcheck disable=SC2329 # run by the trap
back_to_running() {
  [ -n "$api_stopped" ] || return 0
  api_stopped=""
  printf '\033[31mError:\033[0m %s\n' "The upgrade stopped before the new version was started." >&2
  if [ -n "$env_bak" ] && [ -f "$env_bak" ]; then cp -p "$env_bak" .env; fi
  if compose up -d api >/dev/null 2>&1; then
    echo "       .env is as it was, and the version that was running runs again." >&2
  else
    echo "       The API is stopped: check .env${env_bak:+ (the copy from before is $env_bak)} and run ./portal.sh up." >&2
  fi
}
trap back_to_running EXIT
if [ -n "$backup" ] && "$ENGINE" volume inspect "${project}_portal-data" >/dev/null 2>&1; then
  [ -d backups ] || (umask 077 && mkdir backups)
  backup_file="backups/pre-upgrade-$VERSION-$(date +%Y%m%d-%H%M%S).tar.gz"
  if [ -n "$start" ]; then
    ./portal.sh backup --stop --leave-stopped "$backup_file"
    api_stopped=1
  else
    ./portal.sh backup --stop "$backup_file"   # --no-start: the running version goes on
  fi
fi

# --- Point .env at this version's images ------------------------------------------
env_bak=".env.bak-$(date +%Y%m%d%H%M%S)"
cp -p .env "$env_bak"
setenv API_IMAGE "$API_IMAGE"
setenv WEB_IMAGE "$WEB_IMAGE"
if "$ENGINE" image inspect "$OPENLDAP_IMAGE" >/dev/null 2>&1; then setenv OPENLDAP_IMAGE "$OPENLDAP_IMAGE"; fi
mkdir -p license
# config without -q: podman-compose 1.0.x has no -q (it fails as an unknown option).
compose config >/dev/null || die "The compose configuration is invalid; check .env."
say "Settings now use $API_IMAGE and $WEB_IMAGE"

# The license volume is kept as is. A license.lic here goes into .env as ENS_LICENSE, which the API
# installs as it starts unless a different usable license, or a newer revision of it, is installed.
if [ -f license/license.lic ]; then
  ./portal.sh license --if-missing license/license.lic
fi

# True unless it is certain that no API container was created from the new image: what cannot
# be read counts as created, because the version that ran before must never be started over data
# the new one may already have changed.
new_api_was_created() {
  local ids id image
  ids="$("$ENGINE" ps -a -q --filter "label=com.docker.compose.project=$(engine_project)" \
      --filter "label=com.docker.compose.service=api" 2>/dev/null)" || return 0
  for id in $ids; do
    image="$("$ENGINE" inspect -f '{{.Config.Image}}' "$id" 2>/dev/null)" || return 0
    if [ -z "$image" ] || [ "$image" = "$API_IMAGE" ]; then return 0; fi
  done
  return 1
}

if [ -n "$start" ]; then
  # Starting can fail before anything is replaced (a port that is taken, a project the engine
  # refuses) or after the new API was created (it did not become ready). Only in the first case
  # is it safe to go back to the version that ran, and then this script does.
  if ! ./portal.sh up; then
    if new_api_was_created; then
      api_stopped=""
      printf '\033[31mError:\033[0m %s\n' "The new version was created but did not come up (above, and ./portal.sh logs api)." >&2
      echo "       .env names the new images (the one from before is $env_bak). The version that ran is NOT started" >&2
      echo "       again: the new one may have changed the data. Fix what the log reports and run ./portal.sh up;" >&2
      echo "       or go back: ./portal.sh down, put $env_bak back as .env${backup_file:+, ./portal.sh restore $backup_file}," >&2
      echo "       then ./portal.sh up." >&2
      exit 1
    fi
    api_stopped=1   # nothing of the new version exists: .env goes back and the old one runs
    exit 1
  fi
  api_stopped=""
else
  echo "    Start the new version with: ./portal.sh up"
fi
