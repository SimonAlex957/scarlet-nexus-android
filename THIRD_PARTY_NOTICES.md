# Third-Party Notices

This repository contains clean-room runtime, launcher, build tooling, and JIT glue code licensed under the MIT License (see `LICENSE`). It contains **no** copyrighted game binaries or game assets from *Scarlet Nexus* (© BANDAI NAMCO Entertainment Inc.).

Building the Android APK fetches and links the following open-source third-party projects:

## Cranelift (`cranelift-codegen`, `cranelift-frontend`)
- **Project**: Bytecode Alliance / Wasmtime — <https://github.com/bytecodealliance/wasmtime>
- **License**: Apache License 2.0 with LLVM Exception
- **Usage**: On-device x86-64 → ARM64 / x86-64 code generation in the clean-room Lazy JIT (`jit/`).

## `iced-x86`
- **Project**: <https://github.com/icedland/iced>
- **License**: MIT License
- **Usage**: x86-64 instruction decoding in `jit/`.

## DXVK Native 1.9.2b
- **Project**: <https://github.com/Joshua-Ashton/dxvk-native> (upstream <https://github.com/doitsujin/dxvk>)
- **License**: zlib/libpng License
- **Usage**: Direct3D 11 & DXGI translation layer over Vulkan (with Android WSI in `gfx/dxvk/`).

## SDL3 (3.2.12)
- **Project**: <https://github.com/libsdl-org/SDL>
- **License**: zlib License
- **Usage**: Android Activity/window lifecycle, touch/mouse/gamepad input, and audio playback (`android/`).

## libadrenotools and liblinkernsbypass
- **Project**: <https://github.com/bylaws/libadrenotools>, <https://github.com/bylaws/liblinkernsbypass>
- **License**: BSD 2-Clause License (Copyright (c) 2021, Billy Laws)
- **Usage**: Loads a Vulkan driver the player supplies (for example Mesa Turnip) instead of the system driver on Android, when one is selected. No driver is included in the APK.

## `stb_vorbis` / `stb`
- **Project**: <https://github.com/nothings/stb>
- **License**: MIT / Public Domain (Unlicense)
- **Usage**: Optional runtime utility headers.

## JavaSteam
- **Project**: <https://github.com/Longi94/JavaSteam>
- **License**: MIT License
- **Usage**: Steam account authentication and Steam content/CDN access for on-device game downloads.

## Bouncy Castle, Okio, and Zstandard
- **Projects**: <https://www.bouncycastle.org/>, <https://github.com/square/okio>, <https://github.com/square/zstd-kmp>
- **Licenses**: MIT (Bouncy Castle), Apache License 2.0 (Okio and Zstandard)
- **Usage**: Cryptographic provider, I/O utilities, and Zstandard decompression used by Steam depot downloads.

## Kotlinx Coroutines
- **Project**: <https://github.com/Kotlin/kotlinx.coroutines>
- **License**: Apache License 2.0
- **Usage**: Asynchronous Steam client and depot operations.

## Game Trademarks & Copyright
*Scarlet Nexus* is a trademark and copyrighted work of BANDAI NAMCO Entertainment Inc. Unreal Engine is a trademark or registered trademark of Epic Games, Inc. This is an independent, unofficial open-source compatibility project and is not affiliated with or endorsed by BANDAI NAMCO Entertainment Inc., BANDAI NAMCO Studios Inc., Valve, or Epic Games, Inc. A Steam account entitled to the game is required for direct downloads. Game files are downloaded to the player's device, are not included with the APK, and are never modified.
