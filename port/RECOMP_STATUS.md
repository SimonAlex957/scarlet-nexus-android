# Port status: Scarlet Nexus (Android, clean-room lazy JIT)

Started 2026-12-12 as a fork of `zwaetschge/the-cabin-factory-android` at `61d41c6`.

## Target build (Steam, analysed 2026-12-12)

| | |
|---|---|
| Steam app / build | 775500 / 8358165 |
| Engine | Unreal Engine `++UE4+Release-4.25Plus M3` |
| Executable | `ScarletNexus-Win64-Shipping.exe`, 87,546,712 bytes, PE32+ x64, image base `0x140000000` |
| SHA-256 (exe, as shipped) | `3cd7ed4084ec39e5c9a58ebc57cda5693e98beb3fa5994b99a3063e40bad1839` |
| SHA-256 (`.text` raw data) | `12a42ebe20222096fd527cb2e46674021623d662f2eb2e63a7960d25ba88503f` |
| Functions in `.pdata` | 273,535 |
| Graphics | D3D11 (`d3d11.dll`, `dxgi.dll`); D3D12 delay-loaded and optional |
| Middleware | CRIWARE (statically linked), PhysX 3 / APEX / NvCloth / Blast DLLs, SDL2, Vorbis, Media Foundation (video) |
| DRM | SteamStub (entry point in `.bind`, code section not encrypted). No Denuvo, no anti-cheat strings |

## What changed from the template

- Names, package (`io.github.solberlight.scarletnexus`), paths, Steam AppID, APK name, signing env vars (`SNPORT_*`).
- **SteamStub is gated on Steam ownership.** The template unconditionally entered the original entry point
  of a SteamStub-wrapped image. Here `runtime/src/modules.c` does that only when the launcher passes a
  confirmed owner (`owner=775500`, from `SteamOwnership.java`: Steam QR sign-in, then an owned-games check),
  and only if the wrapper header decodes to app 775500, unencrypted code and an entry point inside `.text`.
  Otherwise it refuses to start. The launcher also requires the known `.text` hash (`GameImporter`).
  `steam.c`'s in-process Steam API answers (`BIsSubscribed`, app ID) are tied to the same confirmation.
- `runtime/src/modules_lazy.c` maps the game's own DLLs (SDL2, PhysX/APEX/NvCloth, Ogg/Vorbis, Blast) next to
  the executable. `W64_MAX_MODULES` 16 → 32.
- `GWLP_HINSTANCE` returns the executable's base instead of a fixed address left over from an earlier port.
- UE5-only settings (Lumen, Nanite, HairStrands, TSR) replaced by UE4 `[SystemSettings]` and lighter
  Scalability tiers under `Saved/Config/WindowsNoEditor`.
- Importer checks for `pakchunk0-WindowsNoEditor.pak` and `global.{ucas,utoc}`.
- New procedural launcher icon (abstract, no game art).

## Windows functions the runtime does not implement yet

Of the executable's 1,138 imported functions, 825 (72%) are implemented by the template runtime. Of the other
313, about 159 belong to DLLs shipped with the game, now mapped from the player's copy. The rest (~154) need
implementing, mostly:

| DLL | Missing | Notes |
|---|---|---|
| MSVCP140 | 49 | C++ runtime (streams, locale, threads) |
| MF / MFPlat / MFReadWrite | 16 | Media Foundation: Unreal's WmfMedia video playback |
| ADVAPI32 | 14 | registry, crypto provider, security |
| KERNEL32 | 14 | |
| CRYPT32 | 6 | certificate store (HTTP/TLS) |
| SETUPAPI / GDI32 / IMM32 / ucrt / others | ~55 | mostly stubs |

The full list is produced by the analysis scripts (not in this repo, since it is derived from the binary).

## Not done / unknown

- Desktop host (Linux x86-64, Xvfb, `W64_OWNER_APPID=775500` on a machine whose Steam account owns the game):
  engine start-up, PhysX/Blast DLLs, Steam API, D3D11 device and swap chain through DXVK, first presents.
  Fixed on the way: `-nosplash` by default (the splash loads its image through WIC), CPUID leaf 0x80000006
  (UE4 divides by the reported cache-line size), `_beginthreadex`, JIT block limit raised to 262,144
  instructions (largest function is 352 KB).
- On-device (AYN Thor, Android 13): launcher, import from SD card, build check and Steam sign-in work; the game
  plays (notices, menu, cutscenes, tutorial).

## On-device fixes for v0.1

- **Flicker.** The template's DXVK `relaxedBarriers` let Unreal's auto exposure read a half-written value
  (sky glow pumping), and the async pipeline compiler skipped draws (stale copies of dialogs at the screen
  edges). Both are off by default (`android/native/android_main.c`).
- **Qualcomm driver.** Small exposure dips remain on Qualcomm's Vulkan driver and are gone with Mesa Turnip,
  which the app loads through libadrenotools when the player supplies one in `files/driver/`
  (`gfx/hp_d3d11.cpp`, DXVK loader patched in `gfx/dxvk/prepare.py`).
- **Game-thread CPU time.** The new sampling profiler (`W64_PROF=1`, `runtime/src/core.c`) showed 45–70% of the
  game thread and ~20% of the render thread inside the `rt_sigprocmask` system call. Every call to a guest
  function with a C++ EH/unwind handler arms a host landing pad with `setjmp`, and bionic's `setjmp` saves the
  signal mask with a system call each time. The landing pads now use `_setjmp`/`_longjmp`
  (`runtime/src/w64_jit.c`, `runtime/include/eh64.{h,c}`); no signal handler unwinds through them.
- More missing imports found while playing: `_beginthreadex`/`_endthreadex`, `exp2f`,
  `__stdio_common_vsscanf`, `_fpclass`, `wcsnlen`, `_wgetenv`.

## Next

- Measure the effect of the `_setjmp` change in heavy scenes, then the next profiler hot spots (JIT call
  bookkeeping `nt_finish_call` / `se_jit_call_nt_*`, about 5–8% of the game thread).
- Missing imports still logged: `WinHttpGetDefaultProxyConfiguration`, `CertOpenSystemStoreW`,
  `ImmGetProperty`, Media Foundation (video playback).
- A launcher option to pick a driver package instead of copying it to `files/driver/`.
- JIT instruction coverage for UE 4.25 + CRIWARE code (AVX is not used by the executable as far as strings show).
- CRIWARE audio output path (DirectSound / XAudio2), Media Foundation video, D3D11 on Adreno through DXVK.
