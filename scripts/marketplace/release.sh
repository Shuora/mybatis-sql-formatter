#!/usr/bin/env bash
set -euo pipefail

# Build, sign and publish a plugin version to JetBrains Marketplace.
#
# Prerequisites:
#   - Change notes for <version> added to build.gradle.kts and plugin.xml.
#   - Credentials available via $MSF_MARKETPLACE_ENV or ~/.config/msf-marketplace/env.sh
#     (PUBLISH_TOKEN, CERTIFICATE_CHAIN, PRIVATE_KEY). See docs/marketplace/README.md.
#   - The script never commits; review and commit the version bump yourself.

usage() {
  cat <<'EOF'
Usage: scripts/marketplace/release.sh <version> [--dry-run] [--skip-tests] [--skip-verify]

  <version>      New SemVer version (x.y.z), must be >= gradle.properties `version`.
  --dry-run      Bump version, run gates and build the signed zip, but do not upload.
  --skip-tests   Skip `./gradlew test`.
  --skip-verify  Skip `./gradlew verifyPlugin`.
EOF
}

version=""
dry_run=false
skip_tests=false
skip_verify=false

for arg in "$@"; do
  case "$arg" in
    -h|--help)
      usage
      exit 0
      ;;
    --dry-run) dry_run=true ;;
    --skip-tests) skip_tests=true ;;
    --skip-verify) skip_verify=true ;;
    -*)
      echo "Unknown option: $arg" >&2
      usage >&2
      exit 2
      ;;
    *)
      if [[ -n "$version" ]]; then
        echo "Unexpected argument: $arg" >&2
        usage >&2
        exit 2
      fi
      version="$arg"
      ;;
  esac
done

if [[ -z "$version" ]]; then
  usage >&2
  exit 2
fi

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "Version must be SemVer x.y.z, got: $version" >&2
  exit 2
fi

props="gradle.properties"
current="$(sed -n 's/^version *= *//p' "$props" | head -n 1)"
if [[ -z "$current" ]]; then
  echo "Cannot read 'version' from $props" >&2
  exit 1
fi

highest="$(printf '%s\n%s\n' "$current" "$version" | sort -V | tail -n 1)"
if [[ "$highest" == "$current" && "$version" != "$current" ]]; then
  echo "Version $version is lower than current $current; Marketplace requires a higher version." >&2
  exit 1
fi

for f in build.gradle.kts src/main/resources/META-INF/plugin.xml; do
  if ! grep -qE "<li>${version//./\\.}([^0-9]|$)" "$f"; then
    echo "Missing change-notes entry '<li>$version - ...' in $f; add it before releasing." >&2
    exit 1
  fi
done

env_file="${MSF_MARKETPLACE_ENV:-$HOME/.config/msf-marketplace/env.sh}"
if [[ -f "$env_file" ]]; then
  # shellcheck disable=SC1090
  source "$env_file"
fi
for name in PUBLISH_TOKEN CERTIFICATE_CHAIN PRIVATE_KEY; do
  if [[ -z "${!name:-}" ]]; then
    echo "Missing $name; create $env_file with the Marketplace credentials (see docs/marketplace/README.md)." >&2
    exit 1
  fi
done

if [[ -z "${JAVA_HOME:-}" && -d /home/shuora/.jdks/jdk-25.0.5.1+2 ]]; then
  export JAVA_HOME=/home/shuora/.jdks/jdk-25.0.5.1+2
fi
if [[ -z "${JAVA_HOME:-}" ]]; then
  echo "JAVA_HOME is not set; export JDK 25 before running this script." >&2
  exit 1
fi

if [[ "$version" == "$current" ]]; then
  echo "gradle.properties is already at $version; skipping version bump (resuming a previous attempt or --dry-run)."
else
  sed -i -E "s/^version *=.*/version = $version/" "$props"
  sed -i -E "s/^pluginVersion *=.*/pluginVersion = $version/" "$props"
  echo "Bumped gradle.properties to $version."
fi

if command -v git >/dev/null 2>&1 && git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  if ! git diff --quiet || ! git diff --cached --quiet; then
    echo "Warning: uncommitted changes are present and will be included in this release." >&2
  fi
fi

if ! $skip_tests && ! $skip_verify; then
  ./gradlew test verifyPlugin --offline
elif ! $skip_tests; then
  ./gradlew test --offline
elif ! $skip_verify; then
  ./gradlew verifyPlugin --offline
fi

if $dry_run; then
  ./gradlew signPlugin --offline
  echo "Dry run complete: build/distributions contains the signed $version zip; nothing was uploaded."
else
  # --offline makes IntelliJ Platform Gradle Plugin skip publishPlugin silently.
  ./gradlew publishPlugin
  echo "Published $version to JetBrains Marketplace (Stable channel). Remember to commit the version bump."
fi