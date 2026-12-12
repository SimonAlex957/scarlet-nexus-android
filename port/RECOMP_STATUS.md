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

## v0.2: start-up and CPU time

Measured in the open-world hub on an AYN Thor (render thread ~93% busy, game thread ~86%, GPU ~45%).

- **Start-up from an SD card.** Unreal probes about 5,800 config and plugin files at start, 4,800 of them
  missing. Each missing-file lookup through Android's FUSE layer and the case-insensitive path search took
  ~4.7 ms: 27 s of a normal boot, over 80 s on a slow day. The game folder is read-only, so the runtime
  indexes it once in memory (~450 ms) and answers lookups from the index (`runtime/src/k32_file.c`; any
  write under the folder turns it off). Entry point to renderer: 28 s → 2.9 s.
- **Code table.** 1M slots instead of 256K: a quarter of lookups missed the home slot and 1.3% of functions
  fell into a locked overflow map on every call (`jit/src/arena.rs`). About 10% in heavy scenes.
- **Whole functions.** MSVC splits about 32,000 of the executable's functions into up to 30 `.pdata`
  chunks (`UNW_FLAG_CHAININFO`), many of them hot. The JIT compiled each chunk separately, so every jump
  between chunks was a tail dispatch through the runtime with all guest registers stored and reloaded. A
  compiled unit now covers every chunk of its function (`jit/src/decoder.rs`): 148K → 118K units, tail
  dispatch 4.3% → 0.8% of the game thread, hub 35.2 → 32.0 ms per frame.
- **Call sites.** A guest call probes the code table inline and calls compiled code directly; error exits
  share one cold block per function and the slow paths sit after the hot code (−9.5% code size). `LOCK`
  instructions, `XADD` and `CMPXCHG` are inline atomics (LSE where the CPU has it). The Cranelift verifier no longer runs in
  production (about 15% of compile time).
- **Thread placement.** Android's scheduler kept the render and game threads off the prime core. The
  runtime pins the busiest thread to the fastest cores and the next two to the big cluster, and moves them
  back when another process holds the prime core (`runtime/src/core.c`). While testing, a stuck Wi-Fi
  scan thread in Android's system server spent ~70% of the prime core and cut the hub to ~20 fps; a reboot
  cleared it.

## v0.3: ARMv8.2 and fewer register stores

Same hub view, same clocks (p50 / p95 frame time): v0.2 32.0 / ~39 ms → native ARMv8.2 31.6 / 35.1 ms →
JIT gen5 28.8 / 31.2 ms with a warm code cache (29.4 / 31.3 ms on the first, cold start). The opening
cinematic (Blueprint-heavy, game-thread bound): ~31 ms on 0.1.1 → 22.7 ms p50 (p95 26.1 ms); the 0.1.1
recording also had a stray CPU hog on the device, so that comparison is not a clean A/B.

- **ARMv8.2-A minimum.** The native code (runtime, DXVK, SDL, hooks; Rust JIT) is built for ARMv8.2-A with
  LSE, RCpc, dot product and FP16 (Snapdragon 845+), so atomics are single instructions instead of calls
  to `__aarch64_ldadd*`-style helpers (3,170 call sites → 328, those left are in the prebuilt libc++
  locale set-up). The render thread's DXVK reference counting was the main user. The launcher refuses to
  start on CPUs without these features.
- **Dirty guest registers.** At calls, returns and other exits the JIT stored every guest register the
  function writes. It now stores only those changed since they were last stored or loaded: a forward
  dataflow over the function's blocks gives the set at each block entry, the lowering tracks it exactly
  inside a block, and every branch into a block is checked against the analysis (a mismatch recompiles
  the function the old way). Code −10% over the ~111K functions the hub uses.
- **`switch` jump tables.** `jmp reg` from a recognised table (MSVC image-base RVA tables, clang
  table-relative tables, two-level byte tables; found by evaluating the instructions before the jump)
  branches to blocks of the same compiled function through a compare tree; any other value still leaves
  the unit as before. 720 of 907 indirect jumps in the hub's functions are recognised.
- `jit/examples/jitbench.rs` compiles a list of functions offline for AArch64 with and without these
  changes, with Cranelift's verifier on, and reports size and fallbacks (0 errors, 0 fallbacks).

## Next

- The game thread is now the busier one (~95% in the hub, ~97% in the opening cinematic): Blueprint VM
  opcode dispatch (`call [GNatives + op*8]`, many tiny indirect calls), PhysX, world tick. Ideas: inline
  indirect-call target caches at hot call sites, cheaper call/return sequences, hot/cold code layout in
  the cache (L1i misses are high).
- Render thread: DXVK COM calls (~10%) and Windows waits.
- Missing imports still logged: `WinHttpGetDefaultProxyConfiguration`, `CertOpenSystemStoreW`,
  `ImmGetProperty`, Media Foundation (video playback).
- A launcher option to pick a driver package instead of copying it to `files/driver/`.
- JIT instruction coverage for UE 4.25 + CRIWARE code (AVX is not used by the executable as far as strings show).
- CRIWARE audio output path (DirectSound / XAudio2), Media Foundation video, D3D11 on Adreno through DXVK.
