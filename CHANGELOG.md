# Changelog

## 2.0.0-MC-26.2-BETA

- Major performance and stability improvements across chunk generation, saving, and client streaming.
- Improved multi-core Chunky scaling and smoother live FPS/MSPT during fast travel.
- (26.3 didn't exist)

## 2.1.0-MC-26.2-BETA

- Added new config options for chunk send speed, native AVX2/NEON acceleration, terrain compiler, built-in lighting, low-memory chunk encoder, idle autosave, and POI unloading and made the CPU core management adapt to every CPU and better scaling overall.
- Rewrote config file descriptions, Cloth Config tabs, built-in fallback settings screen, and keybind labels.
- Updated startup logging to print the actual mod version from Fabric metadata.
- (26.3 didn't exist)

## 2.1.1-MC-26.2-BETA

- fix: potential NullPointerException when validating modded density functions in NoiseJit.
- fix: -Dchunking.p_core_mode=p_then_any JVM Arg being ignored on clients
- (26.3 didn't exist)

## 2.1.2-MC-26.2-BETA

- add: added a config to change zlib compression level from 1 to 9
- (26.3 didn't exist)

## 2.1.3-MC-26.2-BETA (work in progress)

- refactor: added McCompat/McClientCompat shims and sync core utils
- (First port to 26.3)
