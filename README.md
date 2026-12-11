# NieR:Automata for Android

An experimental native Android port of **NieR:Automata: The End of YoRHa Edition** for arm64 devices.

The project runs the Nintendo Switch version of the game on Android. It reimplements the required Switch services and NVN graphics interface, using Vulkan for rendering. The game's code runs natively on the phone's ARM64 CPU.

> [!IMPORTANT]
> **You must provide your own legally dumped game files and keys.** This repository and its APK releases do not include game code, assets, shaders, firmware, or keys. Support for obtaining or sharing copyrighted game files is not provided.

This is an unofficial fan project and is not affiliated with or endorsed by SQUARE ENIX, PlatinumGames, Virtuos, or Nintendo. NieR:Automata is © SQUARE ENIX.

## Getting started

You need:
- An arm64 Android phone or tablet.
- Android 10 or newer and Vulkan 1.1 support.
- 8 GB RAM recommended.
- Your own dump of the Switch base game, update 1.0.3, and `prod.keys` (plus `title.keys` if required by your dump).
- Around 13 GB of free storage for the prepared game, in addition to temporary space for the source files.

1. Download and install the latest APK from [Releases](../../releases).
2. Open the app and grant the requested file access.
3. Select your base game (`.xci` or `.nsp`), update 1.0.3 (`.nsp`), and keys.
4. Choose **Prepare the game** and keep the app open while it imports the game and prepares the shaders. This is a one-time step.
5. When preparation finishes, choose **Play**.

The prepared data is stored in `Internal storage/NieR Automata`. Once preparation is complete, the original game and update files can be removed from the phone if you need the space.

## Features

The app includes configurable rendering resolution and graphics settings, frame-rate options, dynamic resolution, shadows, bloom, touch controls, gamepad support, language settings, mod loading, save import/export, and log export. Available options can vary by build and device.

## Compatibility and performance

This is an experimental project and compatibility, stability, and performance vary significantly between devices and GPU drivers. Not every device or part of the game is necessarily supported yet.

If you encounter a problem, please report it through [GitHub Issues](../../issues) or the [Discord community](https://discord.gg/rMgRneBTCe). Include:
- Device model and chipset/GPU.
- Android version.
- What you were doing and what went wrong.
- A log exported from the app (**Export logs**).

## How it works

- **Native execution:** the loader maps the game's executable and SDK from ExeFS and runs them on the device's ARM64 CPU. See `runtime/src/nce/`.
- **Switch runtime:** the project builds on the Switch runtime from [Super Mario Bros. Wonder Recomp](https://github.com/BelmanteGu/SuperMarioWonderRecomp), with Android- and NieR-specific changes.
- **Graphics:** the NVN interface is implemented over Vulkan.
- **Game preparation:** the importer applies update 1.0.3, extracts the required game data, and translates the game's shaders to SPIR-V for Vulkan.

## Building

The repository includes a **Build APK** GitHub Actions workflow. See the [Actions tab](../../actions) for available workflow runs and build artifacts.

## Community

Join the [Discord server](https://discord.gg/rMgRneBTCe) for discussion, troubleshooting, and testing. English and Spanish channels are available.

## Credits and license

- Runtime foundation: [SwitchGamesRecomp / Super Mario Bros. Wonder Recomp](https://github.com/BelmanteGu/SuperMarioWonderRecomp) by BelmanteGu / Projeto Belmante (MIT).
- Android port lineage: [Persona 5 Royal for Android](https://github.com/Brandon04Gonzalez/p5r-android).
- Shader translation: [Ryujinx](https://github.com/Ryubing/Ryujinx) (MIT).

This project is licensed under the MIT License; see [LICENSE](LICENSE). Third-party components and notices are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
