#!/usr/bin/env bash
set -euo pipefail

fail() {
  printf '::error::%s\n' "$*" >&2
  exit 1
}

record_tag() {
  local tag_object commit
  tag_object=$(git rev-parse --verify "$GITHUB_REF^{tag}")
  commit=$(git rev-parse --verify "$GITHUB_REF^{commit}")
  [[ "$commit" == "$(git rev-parse HEAD)" && "$commit" == "$(git rev-parse "$GITHUB_SHA^{commit}")" ]] ||
    fail 'The annotated tag and event must identify the commit checked out for this build.'
  printf '%s %s\n' "$tag_object" "$commit"
}

verify_tag() {
  local tag_object=$1 commit=$2 remote_object remote_commit
  [[ "$tag_object" =~ ^[0-9a-f]{40}$ && "$commit" =~ ^[0-9a-f]{40}$ ]] ||
    fail 'Expected an annotated tag object and a commit from the build.'
  remote_object=$(gh api "repos/$GITHUB_REPOSITORY/git/ref/tags/$GITHUB_REF_NAME" --jq '.object | select(.type == "tag") | .sha')
  [[ "$remote_object" == "$tag_object" ]] || fail "Remote tag $GITHUB_REF_NAME changed after validation."
  remote_commit=$(gh api "repos/$GITHUB_REPOSITORY/git/tags/$tag_object" --jq '.object | select(.type == "commit") | .sha')
  [[ "$remote_commit" == "$commit" ]] || fail "Remote tag $GITHUB_REF_NAME does not identify the built commit."
}

read_build_refs() {
  local count=$1 file recorded first
  shopt -s nullglob
  local refs=(ref-*.txt)
  [[ "${#refs[@]}" == "$count" ]] || fail "Expected $count build provenance files, found ${#refs[@]}."
  first=$(cat "${refs[0]}")
  for file in "${refs[@]}"; do
    recorded=$(cat "$file")
    [[ "$recorded" == "$first" ]] || fail 'The release builds used different Git tag objects or commits.'
  done
  read -r TAG_OBJECT TAG_COMMIT <<< "$first"
}

# Return release metadata, or no output when this tag has no release.
release_metadata() {
  local error_file release
  error_file=$(mktemp)
  if release=$(gh release view "$GITHUB_REF_NAME" --repo "$GITHUB_REPOSITORY" --json isDraft,assets,body 2>"$error_file"); then
    rm "$error_file"
    jq -e 'select(.isDraft | type == "boolean")' <<< "$release"
  else
    local lookup_error
    lookup_error=$(cat "$error_file")
    rm "$error_file"
    [[ "$lookup_error" == 'release not found' ]] || fail "Could not inspect release $GITHUB_REF_NAME: $lookup_error"
  fi
}

publish() {
  local expected_object=$1 expected_commit=$2
  shift 2
  local tag=$GITHUB_REF_NAME repo=$GITHUB_REPOSITORY asset release published_checksums digest
  local note='The macOS archive is not notarized by Apple. Gatekeeper may block opening a downloaded copy.'
  verify_tag "$expected_object" "$expected_commit"

  local requested=("$@" SHA256SUMS.txt)
  release=$(release_metadata)
  if [[ -n "$release" ]] && jq -e '.isDraft == false' <<< "$release" >/dev/null; then
    for asset in "${requested[@]}"; do
      jq -e --arg name "$asset" 'any(.assets[]; .name == $name and .size > 0)' <<< "$release" >/dev/null ||
        fail "Published release $tag is missing a non-empty $asset."
    done
    # Compare against the published assets themselves, since a rebuild can produce different bytes.
    published_checksums=$(gh release download "$tag" --repo "$repo" --pattern SHA256SUMS.txt --output -)
    for asset in "$@"; do
      digest=$(jq -er --arg name "$asset" '.assets[] | select(.name == $name) | .digest | select(test("^sha256:[0-9a-f]{64}$"))' <<< "$release") ||
        fail "GitHub has no SHA-256 digest for published asset $asset."
      awk -v asset="$asset" -v hash="${digest#sha256:}" '$2 == asset { count++; matches += ($1 == hash) } END { exit count != 1 || matches != 1 }' \
        <<< "$published_checksums" || fail "Published checksum does not match $asset."
    done
    echo "Published release $tag already has all expected assets."
    return
  fi

  for asset in "$@"; do test -s "$asset" || fail "Build did not supply a non-empty $asset."; done
  sha256sum "$@" > SHA256SUMS.txt
  verify_tag "$expected_object" "$expected_commit"
  if [[ -z "$release" ]]; then
    gh release create "$tag" --repo "$repo" --draft --verify-tag --generate-notes --notes "$note"
  fi
  gh release upload "$tag" "${requested[@]}" --repo "$repo" --clobber
  local notes
  notes=$(gh release view "$tag" --repo "$repo" --json body --jq .body)
  if [[ "$notes" != *"$note"* ]]; then
    gh release edit "$tag" --repo "$repo" --notes "$(printf '%s\n\n%s' "$notes" "$note")"
  fi
  verify_tag "$expected_object" "$expected_commit"
  gh release edit "$tag" --repo "$repo" --draft=false
}

mac_build_version() {
  local major minor patch
  IFS=. read -r major minor patch <<< "${GITHUB_REF_NAME#v}"
  patch=${patch:-0}
  # Shift the major for all macOS build versions so upgrades across 0.x and 1.x stay ordered.
  printf '%s.%s.%s\n' "$((10#$major + 1))" "$minor" "$patch"
}

stamp_macos_release() {
  local app=$1 version=${GITHUB_REF_NAME#v}
  if [[ "$version" =~ ^[0-9]+\.[0-9]+$ ]]; then version+=.0; fi
  plutil -replace CFBundleShortVersionString -string "$version" "$app/Contents/Info.plist"
  # Refresh the ad-hoc signature after modifying the outer bundle metadata.
  codesign --force --sign - --timestamp=none "$app"
  codesign --verify --deep --strict "$app"
}

command=${1:?Expected a release command}
shift
case "$command" in
  record-tag) record_tag ;;
  verify-tag) verify_tag "$@" ;;
  publish-builds) read_build_refs "$1"; shift; publish "$TAG_OBJECT" "$TAG_COMMIT" "$@" ;;
  mac-build-version) mac_build_version ;;
  stamp-macos-release) stamp_macos_release "$@" ;;
  *) fail "Unknown release command $command" ;;
esac
