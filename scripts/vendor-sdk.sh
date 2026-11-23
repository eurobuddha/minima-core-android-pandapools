#!/usr/bin/env bash
# Vendor the reviewed Minima Core IPC client SDK (com.eurobuddha.minimaapi) VERBATIM from AtomiX, which compiles it from
# source like Dexicon. Review 23 Nov 2026 (MAJOR-C): PandaPools used app/libs/minimaapi.aar (sha256
# 412c39024dece22b81cf206bc201cd8c42cf6d8f47d773bf9e2bfbcc681f6d11), which never checked the node app's signer - any app
# installed under an unclaimed node package name could win discovery, answer every command, and in node-seed setup hand
# back an attacker-chosen `seedrandom` base. The source SDK sends nothing to a node app not signed by a known Minima
# build (MinimaAPIMessages.trusted / MinimaAPI.trustCheck) and reads Minima Core 1.8 chunked replies.
# One header line names the source, AtomiX's version and its FULL commit id; the rest is AtomiX's bytes.
# `--check` fails on any drift, on a prebuilt minimaapi.aar coming back (file or Gradle reference), and on any other file
# in the package that is not vendored (UnpinnedNodeTest is PandaPools' own test of the pinning).
set -euo pipefail
cd "$(dirname "$0")/.."
AX=${ATOMIX:-../atomix}
P=com/eurobuddha/minimaapi
MAIN="ChunkAssembler MinimaAPI MinimaAPIListener MinimaAPILogger MinimaAPIMessages MinimaAPIReceive MinimaAPIResponse"
TESTS="ChunkAssemblerTest ChunkedReplyTest GuardedCommandTest MinimaAPIResponseTest NodeChooserTest NodeRoutingTest"
OWNED_TESTS="UnpinnedNodeTest"
VER=$(grep -E 'versionName' "$AX/app/build.gradle" | head -1 | grep -oE '"[^"]+"' | tr -d '"')
SHA=$(git -C "$AX" rev-parse HEAD 2>/dev/null || echo unknown)
head_for() { echo "// VENDORED VERBATIM from apks/atomix $VER ($SHA) $1 by scripts/vendor-sdk.sh — do not edit here; change AtomiX and re-vendor."; }
fail=0; MODE="${1:-}"
one() {  # $1 = src root, $2 = dst root, $3 = class
  local src="$1/$P/$3.java" dst="$2/$P/$3.java"
  [ -f "$src" ] || { echo "SOURCE MISSING: $src"; fail=1; return; }
  if [ "$MODE" = "--check" ]; then
    [ -f "$dst" ] || { echo "MISSING: $dst"; fail=1; return; }
    tail -n +2 "$dst" | cmp -s - "$src" || { echo "DRIFT: $dst"; fail=1; }
  else
    mkdir -p "$(dirname "$dst")"; { head_for "$P/$3.java"; cat "$src"; } > "$dst"
  fi
}
for c in $MAIN; do one "$AX/app/src/main/java" app/src/main/java "$c"; done
for c in $TESTS; do one "$AX/app/src/test/java" app/src/test/java "$c"; done
if [ "$MODE" = "--check" ]; then
  [ ! -e app/libs/minimaapi.aar ] || { echo "PREBUILT SDK: app/libs/minimaapi.aar is back (no signer pinning) — remove it"; fail=1; }
  ! grep -vE '^\s*//' app/build.gradle | grep -q "minimaapi.*\.aar" || { echo "PREBUILT SDK: app/build.gradle depends on a minimaapi .aar"; fail=1; }
  for f in app/src/main/java/$P/*.java app/src/test/java/$P/*.java; do
    [ -f "$f" ] || continue
    b=$(basename "$f" .java)
    case " $OWNED_TESTS " in *" $b "*) continue;; esac
    head -1 "$f" | grep -q '^// VENDORED VERBATIM from apks/atomix ' || { echo "NOT VENDORED: $f"; fail=1; }
  done
  [ $fail = 0 ] && echo "SDK VENDOR PASS — matches apks/atomix $VER ($SHA)" || { echo "SDK VENDOR FAIL — run scripts/vendor-sdk.sh"; exit 1; }
else
  echo "vendored the node SDK from apks/atomix $VER ($SHA)"
fi
