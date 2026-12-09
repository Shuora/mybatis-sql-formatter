#!/usr/bin/env bash
# Issue #31 — prepare the MyBatisCodeHelperPro 3.7.3 plugin directory that the Gradle test runtime
# attaches alongside this plugin.
#
# MBC 3.7.3 bundles a Kotlin 1.9 stdlib/reflect. On the shared headless test classpath those jars
# shadow the platform Kotlin 2.4 stdlib and trip
# "Debug metadata version mismatch. Expected: 1, got 2. Please update the Kotlin standard library."
# fatal coroutine errors during test project setup. This script copies the unpacked MBC plugin,
# pruning the bundled Kotlin stdlib/reflect/common and JetBrains annotations jars so the platform
# Kotlin runtime wins. No MBC production code or descriptor is modified: only its bundled runtime
# jars are excluded from the test attachment.
#
# Usage:
#   bash scripts/prepare-mbc-test-plugin.sh [sourceDir] [preparedDir]
#
# Defaults match this machine's agent cache layout:
#   sourceDir    /home/shuora/.cache/msf-agent/mbc/v373/MyBatisCodeHelper-Pro
#   preparedDir  /home/shuora/.cache/msf-agent/mbc/v373/attached/MyBatisCodeHelper-Pro
set -euo pipefail

SRC=${1:-/home/shuora/.cache/msf-agent/mbc/v373/MyBatisCodeHelper-Pro}
DST=${2:-/home/shuora/.cache/msf-agent/mbc/v373/attached/MyBatisCodeHelper-Pro}

if [ ! -d "$SRC/lib" ]; then
    echo "MBC source plugin directory not found: $SRC" >&2
    exit 2
fi

rm -rf "$DST"
mkdir -p "$DST/lib"

# Preserve any top-level non-lib resources (the 3.7.3 layout keeps plugin.xml inside the main jar).
if [ -d "$SRC" ]; then
    (cd "$SRC" && find . -type f ! -path './lib/*' -print0) |
        while IFS= read -r -d '' file; do
            mkdir -p "$DST/$(dirname "$file")"
            cp "$SRC/$file" "$DST/$file"
        done
fi

excluded=0
copied=0
for jar in "$SRC"/lib/*.jar; do
    base=$(basename "$jar")
    case "$base" in
        kotlin-stdlib*|kotlin-reflect*|kotlin-stdlib-common*|annotations-*)
            echo "prune bundled runtime jar: $base"
            excluded=$((excluded + 1))
            ;;
        *)
            cp "$jar" "$DST/lib/"
            copied=$((copied + 1))
            ;;
    esac
done

echo "prepared MBC test plugin at $DST: $copied jar(s) kept, $excluded bundled runtime jar(s) pruned"
