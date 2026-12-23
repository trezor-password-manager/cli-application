#!/usr/bin/env bash
# Builds what the downloads page offers, into $1 (the web root's additions):
#   downloads/tpm2-<platform>.zip|.tar.gz   tpm2 (and the GUI, if this branch has it) with a Java
#                                           runtime of its own, for Windows, macOS and Linux
#   downloads/tpm2.jar, tpm2-gui.jar       the same for whoever has Java 25 (any platform)
#   downloads/tpm2-firefox-<v>.xpi, firefox-updates.json   the Firefox extension, if signed
#                                           (deploy/sign-firefox.sh): installed and updated from the page
#   downloads/tpm2-firefox-extension.zip, tpm2-chrome-extension.zip   the extension unsigned, per
#                                           browser (Chrome's is what goes to its store)
#   downloads/SHA256SUMS, downloads.html, extension.html    the pages, from site/
# Runs in deploy/Dockerfile's build stage (Linux); $VERSION names the release, $CACHE keeps the
# runtimes it downloads; $SITE is the page's address (default: site/CNAME's); $CHROME_STORE and
# $EDGE_STORE, the extension's store pages, once it's there.
set -euo pipefail

out=$(realpath -m "${1:?usage: package.sh <out dir>}")
version=${VERSION:-dev}
cache=${CACHE:-/tmp/tpm2-cache}
dl="$out/downloads"
work=$(mktemp -d)
mkdir -p "$dl" "$cache"
cd "$(dirname "$0")/.."

platforms=(windows-x64 macos-arm64 macos-x64 linux-x64)
# What the JARs need of Java (jdeps, plus what's loaded by name: locales, charsets, zip files).
modules=java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.sql,java.xml,jdk.accessibility,jdk.charsets,jdk.httpserver,jdk.localedata,jdk.net,jdk.unsupported,jdk.zipfs

echo "== JARs"
./gradlew --no-daemon -q :cli:fatJar
cp cli/build/libs/tpm2.jar "$dl/tpm2.jar"
gui=false
if [ -f gui/build.gradle.kts ]; then
  gui=true
  ./gradlew --no-daemon -q :gui:guiJar
  cp gui/build/libs/tpm2-gui.jar "$dl/tpm2-gui.jar"
fi

echo "== Java runtimes"
# Adoptium's (Eclipse Temurin) JDKs, all of the same release: jlink needs the jmods of exactly its own version.
host_arch=$(uname -m | sed 's/x86_64/x64/; s/arm64/aarch64/')
release=$(curl -fsSL "https://api.adoptium.net/v3/assets/latest/25/hotspot?os=linux&architecture=$host_arch&image_type=jdk" \
  | grep -o '"release_name" *: *"[^"]*"' | head -1 | sed 's/.*"\([^"]*\)"$/\1/')
[ -n "$release" ] || { echo "No Temurin 25 release found" >&2; exit 1; }
echo "Temurin $release"
# Temurin's JDKs come without jmods (the linkable runtime), and jlink needs a platform's jmods to
# make its runtime: they're a download of their own.
fetch() { # <image: jdk|jmods> <os> <arch>: unpacked, its folder printed
  local dir="$cache/$release-$1-$2-$3"
  if [ ! -d "$dir" ]; then
    curl -fsSL -o "$dir.pack" "https://api.adoptium.net/v3/binary/version/${release//+/%2B}/$2/$3/$1/hotspot/normal/eclipse"
    rm -rf "$dir.tmp"
    mkdir -p "$dir.tmp"
    if unzip -tq "$dir.pack" >/dev/null 2>&1; then unzip -q "$dir.pack" -d "$dir.tmp"; else tar -xzf "$dir.pack" -C "$dir.tmp"; fi
    rm "$dir.pack"
    mv "$dir.tmp" "$dir"
  fi
  echo "$dir"
}
jmods() { # <os> <arch>: the folder with its .jmod files
  local found
  found=$(find "$(fetch jmods "$1" "$2")" -name java.base.jmod)
  [ -n "$found" ] || { echo "No jmods for $1-$2" >&2; exit 1; }
  dirname "$found"
}
jlink=$(find "$(fetch jdk linux "$host_arch")" -path '*/bin/jlink' -type f)
[ -x "$jlink" ] || { echo "No jlink in the Linux JDK" >&2; exit 1; }

for p in "${platforms[@]}"; do
  echo "== tpm2-$p"
  case $p in
    windows-x64) mods=$(jmods windows x64) ;;
    macos-arm64) mods=$(jmods mac aarch64) ;;
    macos-x64) mods=$(jmods mac x64) ;;
    linux-x64) mods=$(jmods linux x64) ;;
  esac
  dir="$work/tpm2"
  rm -rf "$dir"
  mkdir -p "$dir"
  "$jlink" --module-path "$mods" --add-modules "$modules" --output "$dir/runtime" \
    --strip-debug --no-header-files --no-man-pages --compress=zip-6
  cp "$dl/tpm2.jar" "$dir/"
  $gui && cp "$dl/tpm2-gui.jar" "$dir/tpm2-gui.jar"
  if [ "$p" = windows-x64 ]; then
    printf '@"%%~dp0runtime\\bin\\java.exe" --enable-native-access=ALL-UNNAMED -jar "%%~dp0tpm2.jar" %%*\r\n' > "$dir/tpm2.cmd"
    $gui && printf '@start "" "%%~dp0runtime\\bin\\javaw.exe" --enable-native-access=ALL-UNNAMED -jar "%%~dp0tpm2-gui.jar" %%*\r\n' > "$dir/tpm2-gui.cmd"
  else
    printf '#!/bin/sh\ndir=$(cd "$(dirname "$0")" && pwd)\nexec "$dir/runtime/bin/java" --enable-native-access=ALL-UNNAMED -jar "$dir/tpm2.jar" "$@"\n' > "$dir/tpm2"
    $gui && printf '#!/bin/sh\ndir=$(cd "$(dirname "$0")" && pwd)\nexec "$dir/runtime/bin/java" --enable-native-access=ALL-UNNAMED%s -jar "$dir/tpm2-gui.jar" "$@"\n' \
      "$([ "${p%%-*}" = macos ] && echo ' -Xdock:name=tpm2')" > "$dir/tpm2-gui"
    chmod +x "$dir/tpm2" "$dir"/tpm2-gui 2>/dev/null || true
  fi
  cat > "$dir/README.txt" <<TXT
tpm2 $version for $p, with its own Java runtime (nothing else to install).

  tpm2-gui   the window (if this build has it)
  tpm2       the full-screen terminal interface; "tpm2 --help" lists the commands

Keep the folder together. The browser extension: run "tpm2 browser install" once.
https://trezor-password-manager.com
TXT
  (cd "$work" && if [ "$p" = windows-x64 ]; then zip -qr "$dl/tpm2-$p.zip" tpm2; else tar -czf "$dl/tpm2-$p.tar.gz" tpm2; fi)
done

echo "== Browser extension"
site=${SITE:-https://$(tr -d '[:space:]' < site/CNAME)}
for b in firefox chrome; do
  rm -rf "$work/ext" && cp -r browser/extension "$work/ext" && rm -f "$work/ext/README.md"
  jq --arg update "$site/downloads/firefox-updates.json" -f "browser/$b.jq" browser/extension/manifest.json > "$work/ext/manifest.json"
  (cd "$work/ext" && zip -qr "$dl/tpm2-$b-extension.zip" .)
done
# Signed by Mozilla (deploy/sign-firefox.sh): the newest, and where Firefox looks for updates.
xpi=$(ls deploy/signed/*.xpi 2>/dev/null | sort -V | tail -1 || true)
if [ -n "$xpi" ]; then
  xpi_version=$(unzip -p "$xpi" manifest.json | jq -r .version)
  cp "$xpi" "$dl/tpm2-firefox-$xpi_version.xpi"
  printf '{"addons":{"browser@tpm2":{"updates":[{"version":"%s","update_link":"%s/downloads/tpm2-firefox-%s.xpi"}]}}}\n' \
    "$xpi_version" "$site" "$xpi_version" > "$dl/firefox-updates.json"
fi

echo "== Page"
(cd "$dl" && sha256sum -- * > SHA256SUMS)
size() { numfmt --to=iec --suffix=B --format=%.1f "$(stat -c %s "$dl/$1")"; }
row() { # <file> <what> <how>
  [ -f "$dl/$1" ] || return 0
  printf '  <tr><td><a href="downloads/%s">%s</a></td><td>%s</td><td>%s</td><td>%s</td></tr>\n' "$1" "$1" "$2" "$3" "$(size "$1")"
}
gui_note() { $gui && echo "$1" || echo "$2"; }
{
  printf '<p class="lead">Version %s, built %s.</p>\n' "$version" "$(date -u +%Y-%m-%d)"
  echo '<h2>With everything included</h2>'
  echo '<p>Unpack and run: each comes with the Java runtime it needs.</p>'
  echo '<table class="downloads"><tr><th>Download</th><th>For</th><th>Run</th><th>Size</th></tr>'
  row tpm2-windows-x64.zip "Windows (64-bit)" "$(gui_note '<code>tpm2-gui.cmd</code>, or <code>tpm2.cmd</code> in a terminal' '<code>tpm2.cmd</code> in a terminal')"
  row tpm2-macos-arm64.tar.gz "macOS, Apple silicon" "$(gui_note '<code>tpm2-gui</code>, or <code>tpm2</code> in Terminal' '<code>tpm2</code> in Terminal')"
  row tpm2-macos-x64.tar.gz "macOS, Intel" "$(gui_note '<code>tpm2-gui</code>, or <code>tpm2</code> in Terminal' '<code>tpm2</code> in Terminal')"
  row tpm2-linux-x64.tar.gz "Linux (x86-64)" "$(gui_note '<code>tpm2-gui</code>, or <code>tpm2</code> in a terminal' '<code>tpm2</code> in a terminal')"
  echo '</table>'
  echo '<h2>With Java 25 installed</h2>'
  echo '<table class="downloads"><tr><th>Download</th><th>For</th><th>Run</th><th>Size</th></tr>'
  row tpm2.jar "Any (the terminal interface and commands)" "<code>java --enable-native-access=ALL-UNNAMED -jar tpm2.jar</code>"
  row tpm2-gui.jar "Any (the window)" "<code>java --enable-native-access=ALL-UNNAMED -jar tpm2-gui.jar</code>"
  echo '</table>'
  echo '<h2 id="extension">Browser extension</h2>'
  echo '<p>For Firefox, Chrome, Edge and Brave: <a href="extension.html">install it and set it up</a>.</p>'
  echo '<p>Checksums (SHA-256): <a href="downloads/SHA256SUMS">SHA256SUMS</a>.</p>'
} > "$work/rows.html"
{
  echo '<table class="downloads"><tr><th>Download</th><th>For</th><th>Install</th><th>Size</th></tr>'
  [ -n "$xpi" ] && row "tpm2-firefox-$xpi_version.xpi" "Firefox 130+" "Click it in Firefox: it asks to add it, and keeps it up to date."
  [ -n "${CHROME_STORE:-}" ] && printf '  <tr><td><a href="%s">Chrome Web Store</a></td><td>Chrome, Brave</td><td>Add to Chrome.</td><td></td></tr>\n' "$CHROME_STORE"
  [ -n "${EDGE_STORE:-}" ] && printf '  <tr><td><a href="%s">Edge Add-ons</a></td><td>Edge</td><td>Get.</td><td></td></tr>\n' "$EDGE_STORE"
  row tpm2-firefox-extension.zip "Firefox 130+ (unsigned)" "Unpack; <code>about:debugging</code> › Load Temporary Add-on › <code>manifest.json</code> (until Firefox restarts)."
  row tpm2-chrome-extension.zip "Chrome 133+, Edge, Brave, Chromium" "Unpack; <code>chrome://extensions</code> › Developer mode › Load unpacked."
  echo '</table>'
  echo '<p>Checksums (SHA-256): <a href="downloads/SHA256SUMS">SHA256SUMS</a>.</p>'
} > "$work/extension-rows.html"
page() { # <page> <rows>: site/<page>.html with the rows where <!-- <page> --> is
  awk -v rows="$2" -v mark="<!-- $1 -->" 'index($0, mark) { while ((getline line < rows) > 0) print line; next } { print }' \
    "site/$1.html" > "$out/$1.html"
}
page downloads "$work/rows.html"
page extension "$work/extension-rows.html"
rm -rf "$work"
ls -la "$dl"
