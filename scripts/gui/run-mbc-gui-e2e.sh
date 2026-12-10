#!/usr/bin/env bash
#
# issue #37 — real GUI recheck: with MBC attached and its formatter seeded as
# "No formatter", the plugin's whole-file Reformat Code entry still fires and
# backfills the Mapper XML on disk.
#
# Scope adjustment (2026-12-10): MBC Pro completion / go-to-symbol / code
# generation are NOT verified here (activation restriction); those are left for
# a licensed environment. This script only rechecks the formatting entry.
#
# Prerequisites on this machine:
#   - Xvfb on PATH (no window manager required; keyboard injection goes through
#     the JBR AWT Robot, mouse clicks are not relied on)
#   - IDEA Ultimate install at $IDE (auto-detected build from build.txt)
#   - JBR either at $JBR or unpacked automatically from the Gradle jbr_jcef
#     cache tarball
#   - the MBC prepared attachment produced by scripts/prepare-mbc-test-plugin.sh
#
# Evidence lands in $EVID (default docs/research/evidence/mbc-gui-e2e inside the
# repo). The script is idempotent: fixed runtime dirs, files overwritten, prior
# IDE process stopped by pid; no file deletion is performed.
#
# Reproduce:
#   bash scripts/gui/run-mbc-gui-e2e.sh
#
set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CACHE="${MSF_CACHE:-/home/shuora/.cache/msf-agent}"
IDE="${IDEA_HOME:-$CACHE/ide-iu/IU-2026.2.6}"
JBR="${JBR:-$CACHE/jbr-jcef}"
RUNTIME="${RUNTIME:-$CACHE/gui-e2e-37/run}"
EVID="${EVID:-$REPO/docs/research/evidence/mbc-gui-e2e}"
DISPLAY_NUM="${DISPLAY_NUM:-99}"
DISPLAY=":$DISPLAY_NUM"
PROJECT="$RUNTIME/project"
MAPPER="$PROJECT/src/main/resources/CoexistenceMapper.xml"
GOLDEN_INPUT="$REPO/src/test/testData/golden/mbc-coexistence-basic/input.xml"
GOLDEN_EXPECTED="$REPO/src/test/testData/golden/mbc-coexistence-basic/expected.xml"
PLUGIN_ZIP="$REPO/build/distributions/mybatis-sql-formatter-0.1.0.zip"
MBC_DIR="$CACHE/mbc/v373/attached/MyBatisCodeHelper-Pro"

log() { echo "[run-mbc-gui-e2e] $*"; }

# --- 1. plugin distribution -------------------------------------------------
if [ ! -f "$PLUGIN_ZIP" ]; then
  log "plugin zip missing, building with Gradle wrapper $CACHE/bin/gw"
  (cd "$REPO" && "$CACHE/bin/gw" buildPlugin --no-build-cache) || {
    echo "ERROR: buildPlugin failed; pre-build the distribution or set PLUGIN_ZIP" >&2; exit 1; }
fi

# --- 2. MBC prepared attachment --------------------------------------------
if [ ! -d "$MBC_DIR" ]; then
  log "MBC prepared attachment missing, running scripts/prepare-mbc-test-plugin.sh"
  bash "$REPO/scripts/prepare-mbc-test-plugin.sh" || {
    echo "ERROR: MBC attachment preparation failed" >&2; exit 1; }
fi

# --- 3. JBR -----------------------------------------------------------------
if [ ! -x "$JBR/bin/java" ]; then
  TARBALL="$(find "$HOME/.gradle/caches" -name 'jbr_jcef-*.tar.gz' 2>/dev/null | head -1)"
  if [ -z "${TARBALL:-}" ]; then
    echo "ERROR: no JBR at $JBR and no jbr_jcef tarball in Gradle cache" >&2; exit 1
  fi
  log "unpacking JBR from $TARBALL"
  mkdir -p "$JBR"
  tar xzf "$TARBALL" -C "$JBR" --strip-components=1
fi

# --- 4. runtime layout (overwrite; no deletion) ------------------------------
mkdir -p "$RUNTIME/config/options" "$RUNTIME/system" "$RUNTIME/plugins" \
         "$RUNTIME/log" "$RUNTIME/robot" "$PROJECT/src/main/resources" "$EVID"

cat > "$RUNTIME/idea.properties" <<EOF
idea.config.path=$RUNTIME/config
idea.system.path=$RUNTIME/system
idea.plugins.path=$RUNTIME/plugins
idea.log.path=$RUNTIME/log
EOF

cat > "$RUNTIME/idea.vmoptions" <<EOF
-Dawt.toolkit.name=XToolkit
-Xmx2048m
-Djb.restart.disable=true
EOF

# Seed MBC profile as "No formatter". The state component is
# com.ccnode.codegenerator.l.a (PersistentStateComponent<PluginState>); the
# restriction class V.j only denies the platform formatter for MyBatis files
# when profile.useformatter == "No formatter". This file is the persistent
# form of that profile. (The Settings dialog combo itself is not screenshotted
# in this unattended run; see doc §9 limitation note.)
cat > "$RUNTIME/config/options/MyBatisCodeHelper.xml" <<EOF
<application>
  <component name="MyBatisCodeHelper">
    <option name="profile">
      <Profile>
        <option name="useformatter" value="No formatter" />
      </Profile>
    </option>
  </component>
</application>
EOF

# Trust the sample project up front so the Trust Project dialog is skipped.
cat > "$RUNTIME/config/options/trusted-paths.xml" <<EOF
<application>
  <component name="Trusted.Paths">
    <option name="TRUSTED_PROJECT_PATHS">
      <map>
        <entry key="$PROJECT" value="true" />
      </map>
    </option>
  </component>
</application>
EOF

# --- 5. install plugins -----------------------------------------------------
mkdir -p "$RUNTIME/plugins"
( cd "$RUNTIME/plugins" && unzip -o -q "$PLUGIN_ZIP" )
cp -r "$MBC_DIR" "$RUNTIME/plugins/"

# --- 6. sample project ------------------------------------------------------
cp "$GOLDEN_INPUT" "$MAPPER"
cp "$PROJECT/src/main/resources/plain-beans.xml" "$EVID/before-plain-beans.xml" 2>/dev/null || true
cat > "$PROJECT/src/main/resources/plain-beans.xml" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<beans xmlns="http://www.springframework.org/schema/beans">
    <bean id="plainBean" class="com.example.PlainBean" scope="singleton"/>
</beans>
EOF

# --- 7. Xvfb -----------------------------------------------------------------
if [ -f "$RUNTIME/xvfb.pid" ]; then
  XPID="$(cat "$RUNTIME/xvfb.pid" 2>/dev/null || true)"
  if [ -n "${XPID:-}" ] && kill -0 "$XPID" 2>/dev/null; then :; else XPID=""; fi
else XPID=""; fi
if [ -z "${XPID:-}" ]; then
  Xvfb "$DISPLAY" -screen 0 1600x1000x24 > "$RUNTIME/xvfb.log" 2>&1 &
  echo $! > "$RUNTIME/xvfb.pid"
  sleep 2
fi

# --- 8. compile RobotShot ----------------------------------------------------
export DISPLAY
"$JBR/bin/javac" -d "$RUNTIME/robot" "$REPO/scripts/gui/RobotShot.java" || {
  echo "ERROR: RobotShot compilation failed" >&2; exit 1; }
robot() { "$JBR/bin/java" -cp "$RUNTIME/robot" RobotShot "$@"; }

# --- 9. launch IDE ------------------------------------------------------------
if [ -f "$RUNTIME/idea.pid" ]; then
  PID="$(cat "$RUNTIME/idea.pid" 2>/dev/null || true)"
  if [ -n "${PID:-}" ]; then kill "$PID" 2>/dev/null || true; sleep 2; kill -9 "$PID" 2>/dev/null || true; fi
pkill -f 'platform-loader.jar' 2>/dev/null || true; sleep 1; pkill -9 -f 'platform-loader.jar' 2>/dev/null || true
fi
: > "$RUNTIME/log/idea.log"

( cd "$RUNTIME" && env -u WAYLAND_DISPLAY XDG_SESSION_TYPE=x11 DISPLAY="$DISPLAY" \
    IDEA_PROPERTIES="$RUNTIME/idea.properties" IDEA_VM_OPTIONS="$RUNTIME/idea.vmoptions" \
    JAVA_HOME="$JBR" IDEA_JDK="$JBR" \
    "$IDE/bin/idea.sh" "$PROJECT" "$MAPPER" > "$RUNTIME/idea-stdout.log" 2>&1 & echo $! > "$RUNTIME/idea.pid" )

log "waiting for plugins to load (idea.log marker) ..."
for i in $(seq 1 120); do
  if grep -q "Loaded custom plugins" "$RUNTIME/log/idea.log" 2>/dev/null; then break; fi
  sleep 2
done
grep "Loaded custom plugins" "$RUNTIME/log/idea.log" || log "WARN: plugin-load marker not observed"

sleep 15
robot shot "$EVID/00-frame-start.png" || true

# First-run dialogs (EUA checkbox -> Continue, Data Sharing -> Continue,
# Trust Project -> OK). Best-effort: if a dialog was already skipped by a
# seeded state file, these keystrokes are harmless on the editor.
robot key SPACE; sleep 1
robot key TAB;   robot key ENTER; sleep 2
robot key TAB;   robot key ENTER; sleep 2
robot key ENTER;  sleep 2
robot shot "$EVID/01-frame-after-dialogs.png" || true

sleep 15
cp "$MAPPER" "$EVID/before-mapper.xml"
robot shot "$EVID/04-editor-before.png" || true

# --- 10. Reformat Code (Ctrl+Alt+L), save, capture after --------------------
robot click 800 300
sleep 1
robot shortcut CONTROL ALT L
sleep 3
# The 2026.2 Reformat Code action opens a confirmation dialog (Run is the default
# focused button); confirm it so the formatting action actually performs instead
# of leaving the dialog up with the editor untouched.
robot key ENTER
sleep 5
robot shortcut CONTROL S
sleep 3
cp "$MAPPER" "$EVID/after-mapper.xml"
robot shot "$EVID/05-editor-after-reformat.png" || true

if diff -u "$GOLDEN_EXPECTED" "$EVID/after-mapper.xml" > "$EVID/after-vs-golden.diff"; then
  FORMAT_OK=1
  log "PASS: on-disk mapper after Reformat Code is byte-identical to the headless golden expected.xml"
else
  FORMAT_OK=0
  log "WARN: after-mapper.xml differs from golden expected.xml; see after-vs-golden.diff"
fi
cp "$PROJECT/src/main/resources/plain-beans.xml" "$EVID/after-plain-beans.xml"
diff -u "$EVID/before-plain-beans.xml" "$EVID/after-plain-beans.xml" \
  > "$EVID/plain-beans-not-reformatted.diff" 2>/dev/null || true

# --- 11. manifest + log excerpt ---------------------------------------------
IDE_BUILD="$(cat "$IDE/build.txt" 2>/dev/null || echo unknown)"
JBR_VERSION="$("$JBR/bin/java" -version 2>&1 | head -1)"
MBC_VERSION="$(grep -o 'MyBatisCodeHelperPro ([^)]*)' "$RUNTIME/log/idea.log" | head -1 || echo unknown)"
PLUGIN_VERSION="$(grep -oE '<version>[^<]+</version>' "$REPO/src/main/resources/META-INF/plugin.xml" | head -1 || true)"

{
  echo "issue=41 gui-severe-fixes"
  echo "date=$(date -Is)"
  echo "host=$(hostname)"
  echo "display=$DISPLAY 1600x1000x24 Xvfb no-WM"
  echo "ide=$IDE_BUILD ($IDE)"
  echo "jbr=$JBR_VERSION"
  echo "plugin=$PLUGIN_VERSION"
  echo "mbc=$MBC_VERSION"
  echo "mbc-profile-seeded=useformatter=No formatter (config/options/MyBatisCodeHelper.xml)"
  echo "pro-verification=SKIPPED by scope adjustment 2026-12-10: completion/go-to/code-generation and activation are left for a licensed environment"
  echo "whole-file-format-match-golden=$FORMAT_OK"
  echo "evidence-dir=$EVID"
  echo "runtime=$RUNTIME (full idea.log kept there; this commit stores the excerpt)"
} > "$EVID/manifest.txt"

grep -E 'Loaded custom plugins|Last Action: ReformatCode|ThreadingAssertions|IndicatorFormatProgress|IllegalStateException|BackgroundableFormatTaskRunner|MyBatisCodeHelperPro|插件未激活' \
  "$RUNTIME/log/idea.log" > "$EVID/idea-log-excerpt.txt" || true

# --- 12. stop IDE, keep Xvfb for a possible rerun ---------------------------
PID="$(cat "$RUNTIME/idea.pid" 2>/dev/null || true)"
if [ -n "${PID:-}" ]; then kill "$PID" 2>/dev/null || true; sleep 2; kill -9 "$PID" 2>/dev/null || true; fi
pkill -f 'platform-loader.jar' 2>/dev/null || true; sleep 2; pkill -9 -f 'platform-loader.jar' 2>/dev/null || true

log "done. evidence: $EVID (whole-file format match golden: $FORMAT_OK)"
[ "$FORMAT_OK" = "1" ]
