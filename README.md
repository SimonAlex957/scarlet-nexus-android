# Scarlet Nexus Port for Android (Clean-Room Lazy JIT)

An unofficial, work-in-progress compatibility port that runs the PC release of *Scarlet Nexus*
(Unreal Engine 4.25, Win64, Direct3D 11) on Android `arm64-v8a` devices, using your own copy of the game.

It is a fork of [The Cabin Factory for Android](https://github.com/zwaetschge/the-cabin-factory-android)
(MIT): a clean-room Windows runtime, an on-device x86-64 → ARM64 Cranelift lazy JIT, DXVK Native over
Vulkan and an SDL3 launcher. See [`port/RECOMP_STATUS.md`](port/RECOMP_STATUS.md) for what works.

> **Status (v0.3): playable, work in progress.** Tested on an AYN Thor (Snapdragon 8 Gen 2, Android 13):
> sign-in, menus, cutscenes, the tutorial and the open-world hub play without visual problems with Mesa
> Turnip (see [Graphics driver](#graphics-driver-adreno)). Menus and light scenes run at 60 fps at 1280×720;
> the open-world hub runs at about 35 fps (29 ms per frame) and the opening cinematic at about 44 fps,
> limited by the CPU (Unreal's game and render threads, see [`port/RECOMP_STATUS.md`](port/RECOMP_STATUS.md)). The first time new areas and effects
> appear, shader compilation causes short hitches; they are cached for later runs.

The on-screen pad hides itself while a hardware controller is connected (for example a handheld's built-in
controls) and comes back when it disconnects. Touch tap and drag-to-look work either way.

## Steam download, your own copy, and ownership

The APK contains **no** game code, symbols or assets. On first launch, sign in with the Steam mobile app and
the app downloads the Windows game depots directly to the phone. Steam account access is used to request the
game's depot manifests, entitlement-gated decryption keys and CDN files. Downloaded chunks and files are
SHA-1 checked against Steam's manifests, and incomplete files can resume after interruption. The refresh
token is encrypted with Android Keystore and is never written in plaintext.

This uses the community JavaSteam client implementation of Steam's client/CDN protocol; Valve does not provide
a public Steamworks API for third-party game downloads, and this integration is unofficial. It downloads the
public Windows depots for app 775500 and requires an account entitled to the game. Plan for about 19 GB of
free space and a reliable connection. The app also continues to support manual folder and ZIP/ZIP64 imports.

1. **Build check.** The launcher hashes the executable's code section and only accepts the supported Steam
   build (8358165). Other builds and modified executables are refused.
2. **Steam sign-in.** The QR code is approved in Steam Mobile; the app never asks for your password. The
   authenticated Steam client session must be entitled to app 775500 before depot keys are provided.
3. **Start.** Steam's DRM wrapper (SteamStub, entry point in `.bind`) normally performs this ownership check
   through a running Steam client, which does not exist on Android. Once ownership is confirmed, the runtime
   enters the game's own entry point in memory instead. The wrapper is checked (signature, app ID 775500,
   unencrypted code) and the files on disk are never changed. Without a confirmed owner the runtime refuses to
   start (`[mod] ... Steam DRM wrapper present ...; refusing to start`).

This is for players running their own copy on their own device.

## Requirements

- Android 10+ (`minSdk 29`), `arm64-v8a`, Vulkan 1.1+, 12 GB RAM or more recommended.
- An ARMv8.2-A CPU with LSE atomics, RCpc, dot product and FP16: Snapdragon 845 or newer; Snapdragon 8 Gen 1
  or newer recommended. The launcher checks `/proc/cpuinfo` and won't start the game on older CPUs.
- A Steam account that owns *Scarlet Nexus*, a network connection, and about 19 GB of free phone storage.

## Installation

1. Install the APK from `out/` (see Building).
2. Open **Scarlet Nexus Port**, tap **Sign in and download from Steam**, then scan and approve the QR code with
   Steam Mobile. The first download is about 19 GB; completed files are retained if you cancel or lose
   connection. Alternatively, import your own PC installation via **Choose Folder** or a ZIP/ZIP64 pack via
   **Choose Data Pack (ZIP)**.
3. Tap **Play**. The first launch compiles the game's functions on the device and caches them
   (`files/user/jit_cache/`, about 190 MB): expect a black screen for one to three minutes, then short
   hitches the first time each area runs. Later launches load the cache and start quickly. An update that
   changes the generated code starts a new cache the same way; the previous version's file is kept (one
   only) and older ones are deleted.

## Graphics driver (Adreno)

With Qualcomm's own Vulkan driver, Unreal's auto exposure occasionally reads a bad value, so the sky glow
dims and recovers. With Mesa **Turnip** it is stable. The app can load a Turnip build you supply, as an
adrenotools package (`meta.json` plus the driver `.so`):

1. Unpack the package into `Android/data/io.github.solberlight.scarletnexus/files/driver/`.
2. Start the game. The app copies the driver to its private storage and loads it through libadrenotools
   instead of the system driver (log: `[vulkan] custom driver ... loaded`). No driver ships in the APK.

To go back to the system driver, remove that folder or set `debug.snport.env` to `SN_VK_DRIVER=0`.

## Building from source

No game files are needed to build:

```sh
./build.sh --lazy        # Docker; writes out/ScarletNexus-Android-Lazy-<version>.apk
```

Without `SNPORT_KEYSTORE` the build signs with a local key it creates in `work/release.keystore`. Keep that
file: an APK signed with a different key cannot be installed over an existing one. `SNPORT_PROFILEABLE=1`
makes the APK profileable from adb (`simpleperf stat --app ...`); release builds are not.

`jit/examples/jitbench.rs` compiles a list of game functions offline (on the build machine, from your own
executable) with and without the JIT's newer optimisations, runs Cranelift's verifier on them, and reports
code size and any fallbacks; see the comment at its top.

## Debug switches

Set at game start from `adb shell setprop debug.snport.env "KEY=VALUE;KEY2=VALUE2"` (91 characters at most;
from PowerShell, quote the value inside the device command):

| Switch | Effect |
|---|---|
| `HP_STUTTER=1` | frame-time summaries every 150 frames, and each slow frame with its pipeline compiles |
| `W64_PROF=1` | sampling profiler: every 20 s, the busiest threads with their hottest game functions, callers, runtime helpers and Windows calls |
| `W64_PIN=0` | no thread placement (by default the busiest thread is pinned to the fastest cores; `setprop debug.snport.pin 0` / `1` switches it while the game runs) |
| `W64_FILES=1` | log every file lookup (operation, result, time, guest caller) to `files/user/files.log` |
| `W64_GAMEIDX=0` | look up game files on the storage instead of the in-memory index of the game folder |
| `W64_JIT_INLINE_CALLS=0`, `W64_JIT_INLINE_ATOMICS=0` | guest calls and `LOCK` instructions through runtime helpers instead of inline code (each setting has its own code cache) |
| `W64_JIT_DIRTY=0` | at calls and returns, store every guest register the function writes, not only those changed since the last store (own code cache) |
| `W64_JIT_JUMP_TABLES=0` | leave `switch` jumps as tail dispatches instead of branches inside the compiled function (own code cache) |
| `W64_JIT_VERIFY=1` | run Cranelift's IR verifier on every compiled function (slow) |
| `SN_VK_DRIVER=0` | use the system Vulkan driver even when a custom one is in `files/driver/` |
| `SN_CVARS=r.X=1,r.Y=0` | extra `[SystemSettings]` lines for `Engine.ini` |
| `DXVK_ASYNC=1`, `HP_RP_MODE=0/1/2` | DXVK async pipelines and render-pass barrier mode (both off by default; they caused flicker) |

## License & credits

MIT (see [LICENSE](LICENSE)). Upstream runtime, JIT and launcher by zwaetschge. Third-party components
(Cranelift, iced-x86, DXVK Native, SDL3, libadrenotools) are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
*Scarlet Nexus* is © BANDAI NAMCO Entertainment Inc.; this project is not affiliated with or endorsed by it.
