#!/usr/bin/env bash
# Package the stage emitted by vendor/peanuts-native/packer/android/build.sh for ShaderPack.
# Build work lives under WORK_DIR; APK assets are written separately to ASSET_DIR/pack.
set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "usage: $0 <upstream-build-work-dir> <asset-work-dir> <asset-output-dir>" >&2
    exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
VENDOR="$ROOT/vendor/peanuts-native"
BUILD_WORK="$(cd "$1" && pwd)"
ASSET_WORK="$2"
ASSET_OUTPUT="$3"
STAGE="$BUILD_WORK/stage"
PROFILES="010056B015FE8000 0100B8E016F76000"

for required in \
    "$STAGE/python/lib/python3.14" \
    "$STAGE/lib/libpython3.14.so" \
    "$STAGE/lib/libzbicdec.so" \
    "$STAGE/lib/libcra.so" \
    "$STAGE/lib/libdmsh_xlate.so" \
    "$STAGE/lib/libSPIRV-Tools-shared.so"; do
    [[ -e "$required" ]] || { echo "missing upstream build output: $required" >&2; exit 1; }
done

rm -rf "$ASSET_WORK" "$ASSET_OUTPUT"
mkdir -p "$ASSET_WORK/python" "$ASSET_WORK/repo/games" "$ASSET_OUTPUT/pack"

# The upstream Android runtime expects Python-home contents directly under <files>/pack/<token>/python.
cp -a "$STAGE/python/." "$ASSET_WORK/python/"
(
    cd "$ASSET_WORK/python"
    zip -q -r -9 "$ASSET_WORK/python.zip" .
)

# Recreate the repository-relative paths expected by scripts/pack_android.py and its packer imports.
# Only this title's profile is staged; games/game.py is the shared profile loader.
cp -a "$VENDOR/scripts" "$ASSET_WORK/repo/scripts"
cp -a "$VENDOR/packer" "$ASSET_WORK/repo/packer"
cp -a "$VENDOR/games/game.py" "$ASSET_WORK/repo/games/game.py"
cp -a "$VENDOR/games/profile_guess.py" "$ASSET_WORK/repo/games/profile_guess.py"
for p in $PROFILES; do cp -a "$VENDOR/games/$p" "$ASSET_WORK/repo/games/$p"; done
# The split only writes shader_map.tsv into a profile that already has one (shader_split.py), and a
# provisional profile such as the Asian release ships none. An empty map is the split's own
# "full scan" marker, so the split then fills it in instead of skipping it.
for p in $PROFILES; do : > "$ASSET_WORK/repo/games/$p/shader_map.tsv"; done
mkdir -p "$ASSET_WORK/repo/engine/gfx" "$ASSET_WORK/repo/engine/peanuts"
cp -a "$VENDOR/engine/gfx/nvn" "$ASSET_WORK/repo/engine/gfx/nvn"
cp -a "$VENDOR/engine/peanuts/reuse" "$ASSET_WORK/repo/engine/peanuts/reuse"
cp -a "$VENDOR/engine/peanuts/nsp_romfs.py" "$ASSET_WORK/repo/engine/peanuts/nsp_romfs.py"
# Runtime source digests and the pinned toolchain expect these vendored dependencies at their original paths.
# The on-device shader step reads only the translator sources; the rest is build-time code.
mkdir -p "$ASSET_WORK/repo/third_party"
cp -a "$VENDOR/third_party/ryujinx" "$VENDOR/third_party/README.md" "$ASSET_WORK/repo/third_party/"
# Desktop (Windows/macOS) translator binaries and tests cannot run on Android.
rm -rf "$ASSET_WORK/repo/packer/dmsh_xlate_bin" "$ASSET_WORK/repo/packer/spirv_cross_bin" "$ASSET_WORK/repo/packer/tests"
find "$ASSET_WORK/repo" -type d -name __pycache__ -prune -exec rm -rf {} +
find "$ASSET_WORK/repo" -type f -name '*.pyc' -delete
(
    cd "$ASSET_WORK/repo"
    zip -q -r -9 "$ASSET_WORK/tools.zip" scripts packer games engine third_party
)

cp "$ASSET_WORK/python.zip" "$ASSET_OUTPUT/pack/python.zip"
cp "$ASSET_WORK/tools.zip" "$ASSET_OUTPUT/pack/tools.zip"
TOKEN="$(cat <(sha256sum "$ASSET_OUTPUT/pack/python.zip" "$ASSET_OUTPUT/pack/tools.zip") | sha256sum | cut -c1-16)"
printf '%s\n' "$TOKEN" > "$ASSET_OUTPUT/pack/version.txt"
[[ "$TOKEN" =~ ^[0-9a-f]{16}$ ]]
printf 'runtime assets staged: token=%s profiles=%s output=%s\n' "$TOKEN" "$PROFILES" "$ASSET_OUTPUT/pack"
