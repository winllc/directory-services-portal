#!/usr/bin/env bash
# Gives the images a release was built from their release tags: the last step before signing,
# run by the release job after its approval (and rehearsed against a local registry on every
# pull request). The image job pushes what it built and tested under a name of its own (the
# "candidate" reference) and hands over the digests; this script adds the version tags to
# exactly those digests, so that what is tagged and signed is what was tested.
#
#   release-images.sh check    the release is free to make: each candidate still is what was
#                              built, and the version's tag is absent or already this build
#   release-images.sh publish  check, then add the tags and read them back
#
# From the environment:
#   IMAGE_BASE       e.g. ghcr.io/winllc/directory-services-portal (images are $IMAGE_BASE-api, -web)
#   VERSION          the release, e.g. 1.4.2 or 1.5.0-rc1
#   CANDIDATE        the tag the image job pushed, e.g. candidate-1.4.2-123456-1
#   API_DIGEST, WEB_DIGEST   sha256:... of what the image job pushed
#   ALLOW_REPLACE    optional: this exact version may be replaced (a deliberate re-release)
#   REHEARSAL        optional: refusals are printed as plain lines, not as annotations on the
#                    workflow run (the pull request rehearsal provokes them on purpose)
#
# A released version is never replaced by accident: when $IMAGE_BASE-<part>:$VERSION exists and
# is another build, the script stops, unless ALLOW_REPLACE names this version. The same build
# again is fine (the release job re-run after a failure further on).
set -euo pipefail

mode="${1:-}"
case "$mode" in check | publish) ;; *) echo "usage: release-images.sh check|publish" >&2; exit 2 ;; esac
: "${IMAGE_BASE:?}" "${VERSION:?}" "${CANDIDATE:?}" "${API_DIGEST:?}" "${WEB_DIGEST:?}"
ALLOW_REPLACE="${ALLOW_REPLACE:-}"

error() { if [ -n "${REHEARSAL:-}" ]; then echo "Refused: $*" >&2; else echo "::error::$*" >&2; fi; }
warning() { if [ -n "${REHEARSAL:-}" ]; then echo "Warning: $*"; else echo "::warning::$*"; fi; }

# Sets DIGEST to the digest a reference has in the registry. Returns 1 (DIGEST empty) when the
# registry says the reference does not exist, and stops the script on any other failure: a
# registry that cannot be asked must not read as "free". Not to be called in $(...), where the
# stop would only end the subshell.
DIGEST=""
lookup() {
  local ref="$1" out err
  DIGEST=""
  # The answer is what the command prints; what it writes to its error output (a warning next
  # to a good answer, or the reason it failed) is kept apart.
  err="$(mktemp)"
  if out="$(docker buildx imagetools inspect "$ref" --format '{{.Manifest.Digest}}' 2>"$err")"; then
    rm -f "$err"
    [[ "$out" =~ ^sha256:[0-9a-f]{64}$ ]] || { error "Unexpected answer about $ref: $out"; exit 1; }
    DIGEST="$out"
    return 0
  fi
  out="$out$(cat "$err")"; rm -f "$err"
  if grep -qiE 'not found|manifest unknown|name unknown' <<<"$out"; then return 1; fi
  echo "$out" >&2
  error "Could not ask the registry about $ref"
  exit 1
}

for d in "$API_DIGEST" "$WEB_DIGEST"; do
  [[ "$d" =~ ^sha256:[0-9a-f]{64}$ ]] || { error "Not a digest: '$d' (the image job gives the digests of what it pushed)"; exit 1; }
done
[[ "$VERSION" =~ ^[0-9A-Za-z][0-9A-Za-z._-]*$ ]] || { error "Not a version that can be an image tag: '$VERSION'"; exit 1; }

# The tags of a release: the version and, for a release that is not a pre-release,
# <major>.<minor> and "latest". (A build of the main branch also writes "latest", until the
# release that follows it moves the tag to the released, signed image: as before this script.)
tags=("$VERSION")
if [[ "$VERSION" =~ ^([0-9]+\.[0-9]+)\.[0-9]+$ ]]; then tags+=("${BASH_REMATCH[1]}" latest); fi

replace=false
if [ -n "$ALLOW_REPLACE" ]; then
  if [ "$ALLOW_REPLACE" = "$VERSION" ]; then replace=true
  else echo "ALLOW_REPLACE names $ALLOW_REPLACE, not this release ($VERSION): ignored"; fi
fi

taken=0
for part in api web; do
  built="$API_DIGEST"; [ "$part" = api ] || built="$WEB_DIGEST"
  image="$IMAGE_BASE-$part"
  # What was pushed for this run is still there, unchanged (this also proves the registry answers).
  lookup "$image:$CANDIDATE" || { error "$image:$CANDIDATE is not in the registry"; exit 1; }
  [ "$DIGEST" = "$built" ] || { error "$image:$CANDIDATE is $DIGEST, and the image job built $built"; exit 1; }
  if lookup "$image:$VERSION"; then
    released="$DIGEST"
    if [ "$released" = "$built" ]; then
      echo "$image:$VERSION is already this build"
    elif [ "$replace" = true ]; then
      warning "$image:$VERSION is $released and will be replaced by $built (RELEASE_ALLOW_REPLACE names this version)"
    else
      error "$image:$VERSION is already released as $released; this run built $built. A released version is not replaced: release a new version, or set the repository variable RELEASE_ALLOW_REPLACE to $VERSION for a deliberate re-release (and remove it afterwards)."
      taken=1
    fi
  else
    echo "$image:$VERSION is free"
  fi
done
[ "$taken" = 0 ] || exit 1
[ "$mode" = publish ] || exit 0

# A plain copy of the manifest under the new tags. Without --prefer-index=false buildx wraps a
# single-platform image in a new index, which has another digest than the one that was tested.
docker buildx imagetools create --help 2>&1 | grep -q -- '--prefer-index' \
  || { error "This buildx cannot copy a manifest unchanged (imagetools create has no --prefer-index)"; exit 1; }
for part in api web; do
  built="$API_DIGEST"; [ "$part" = api ] || built="$WEB_DIGEST"
  image="$IMAGE_BASE-$part"
  args=()
  for t in "${tags[@]}"; do args+=(-t "$image:$t"); done
  docker buildx imagetools create --prefer-index=false "${args[@]}" "$image@$built"
  for t in "${tags[@]}"; do
    lookup "$image:$t" || { error "$image:$t is not there after tagging"; exit 1; }
    [ "$DIGEST" = "$built" ] || { error "$image:$t is $DIGEST after tagging, not the build $built"; exit 1; }
    echo "$image:$t -> $built"
  done
done
