# Vendored Peanuts Native sources

These files are copied verbatim from [igawa6/peanuts-native](https://github.com/igawa6/peanuts-native), commit `7e40b7708a16682d8b7983119bdab896d464d692`.

The subtree contains the Peanuts Android host build, CPU/Horizon host, NVN/Vulkan graphics runtime, Peanuts companion runtime, packing and shader translation tools, dependencies used by the Android host, and the NieR:Automata profile for title ID `010056B015FE8000`. The upstream `LICENSE`, `NOTICE`, `app/NOTICE.md`, and `third_party/README.md` are included here; retain these and the individual component licenses/source headers when building or redistributing.

The Peanuts Android app, JNI launcher, Java UI, and profiles for other games are intentionally excluded. The project’s original NieR app, launcher, importer, and `games/nier` runtime sources remain outside this subtree. Android integration is being added in the parent repository; this directory is source provenance, not a claim that the host is already wired to the existing importer or APK.

Peanuts uses native ARM64 execution with profile-driven NSO rewriting (`patch_nso.py`); `dmsh_xlate` is the GPU shader translator. They are distinct components, not a CPU translator plus a shader translator.

Peanuts Native is GPL-3.0-or-later. The applicable notices and license obligations for components under `third_party/` and other subtrees remain in force; see the copied notices and source headers.
