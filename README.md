<img width="2048" height="577" alt="minecraft_title" src="https://github.com/user-attachments/assets/67bcb369-9740-4aa2-b8b0-47c7d2c68b39" />


# What is Chunking?

Chunking is a fabric mod made to improve the chunk generation, I/O, and loading performance of Minecraft 26.2. This is achieved by taking advantage of multiple CPU cores in parallel, compiling hot worldgen paths, and pacing live chunk streaming so gameplay stays responsive.It is made as superfast alternative to C2ME engine(you can view benchmarks in benchmark folder) and perform faster on low number of threads and with smoother MSPT and FPS.

**Important: Because Chunking works deeply with multithreaded world generation and chunk I/O, always back up your worlds before installing**

**Current release line:** `2.1.2`  
**Author:** NeutrinoDust  
**Environment:** Client and server and singleplayer  
**Loaders:** Fabric  
**Required dependency:** Fabric API only

## Requirements

- Minecraft 26.2
- Fabric Loader 0.19.5 or newer
- Fabric API
- Java 25 or newer
- Mod Menu (optional, adds a settings button in the Mods screen; Cloth Config is bundled and falls back to a built-in screen if missing)

# Vanilla Parity
Same as C2ME, the mod doesn't sacrifice the vanilla functionality and behaviour and generation. But yes the [non-determinism of Minecraft](https://bugs.mojang.com/browse/MC/issues/MC-55596) still comes into play. So the same seed can have different features/decorations.

Eitherways bugs can happen as its just early stage so report any if you find on github issues.

# Compatibility & Recommendations

For the best overall performance, it is recommended to use Chunking alongside Sodium, Lithium, FerriteCore, and ScalableLux. Chunking detects installed optimization mods automatically and yields any overlapping mixins cleanly:

Chunking is compatible with all vanilla-compatible worldgen mods.Tested with Terralith, Biomes O' Plenty, Tectonic, Moog's Voyager Structures, and Dungeons & Taverns as fully functional. Any other worldgen mod should also be fully compatible.

LOD Mods like Distant Horizons, Voxy are fully compatible.It also automatically reduces client worldgen workers to leave headroom for LOD generation.. 

If C2ME is installed alongside Chunking, Chunking turns itself off to avoid conflicts. Standard worldgen mods and datapacks generally work fine, though mods that assume single-threaded worldgen internals can still cause issues.

If you have decent PC to run games the use JVM arg ```-XX:+UseZGC``` to run minecraft. You can test whether default G1GC works better or ZGC on your pc. In my case ZGC showed much better performance.

## Settings & Controls

You can change settings in-game from **Options -> Chunking...**, by pressing `F8`, or through Mod Menu. Everything is also saved to `config/chunking.properties` (created on first launch) and can be overridden with `-Dchunking.<key>=<value>`.

| Key                        |    Default | Range          | What it does                                                                                                                                                                                           |
| -------------------------- | ---------: | -------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `worldgen_workers`         | `0` (auto) | `0-256`        | CPU threads used for generating chunks. `0` picks a count based on your CPU and RAM.                                                                                                                   |
| `adaptive_governor`        |     `true` | `true/false`   | Paces background chunk work to keep FPS and ticks steady while playing. Bypassed during Chunky pregen.                                                                                                 |
| `chunk_send_speed`         |      `100` | `50-200`       | Chunk send speed as a percentage. `100` is the balanced default.                                                                                                                                       |
| `velocity_cone_scheduler`  |     `true` | `true/false`   | Generates and sends chunks ahead of where you're moving first.                                                                                                                                         |
| `client_fps_optimizations` |     `true` | `true/false`   | Extra client pacing to reduce frame spikes during fast travel.                                                                                                                                         |
| `prefer_p_cores`           |     `true` | `true/false`   | Keeps heavier work on performance cores first on hybrid CPUs.                                                                                                                                          |
| `parallel_status_tasks`    |     `true` | `true/false`   | Runs safe chunk generation steps concurrently across workers.                                                                                                                                          |
| `simd_noise`               |     `true` | `true/false`   | Faster terrain noise math with vanilla output.                                                                                                                                                         |
| `native_acceleration`      |     `true` | `true/false`   | Uses bundled native AVX2/NEON libraries when available; falls back to Java otherwise.                                                                                                                  |
| `fast_density_compiler`    |     `true` | `true/false`   | Compiles terrain formulas in memory to speed up chunk generation.                                                                                                                                      |
| `fast_surface_rules`       |     `true` | `true/false`   | Speeds up biome surface placement (grass, sand, stone layers).                                                                                                                                         |
| `fast_lighting`            |     `true` | `true/false`   | Enables built-in lighting optimizations (needs restart; skipped if ScalableLux or Starlight is loaded).                                                                                                |
| `fast_async_saving`        |     `true` | `true/false`   | Writes chunk data in the background to avoid save hitches.                                                                                                                                             |
| `fast_chunk_encoder`       |     `true` | `true/false`   | Uses a lower-allocation chunk encoder when saving; falls back to vanilla for unusual or modded data.                                                                                                   |
| `idle_autosave`            |     `true` | `true/false`   | Saves a chunk during calm idle ticks so periodic autosaves are lighter.                                                                                                                                |
| `unload_unused_poi`        |     `true` | `true/false`   | Unloads village/POI entries when faraway chunks unload.                                                                                                                                                |
| `full_chunk_radius`        | `0` (auto) | `0` or `32-64` | Max render distance allowed on the slider. `0` picks a cap based on allocated RAM.                                                                                                                     |
| `scale_dimension_fog`      |     `true` | `true/false`   | Scales Nether and End fog out to match your render distance (yields to Voxy/Distant Horizons).                                                                                                         |
| `reduce_screen_blur`       |    `false` | `true/false`   | Turns off background blur behind in-game menus.                                                                                                                                                        |
| `live_benchmark_hud`       |    `false` | `true/false`   | Shows the live FPS/MSPT/chunk overlay on startup (`F7` toggles it in-game).                                                                                                                            |
| `compression_level`        |        `1` | `1-9`          | Zlib compression level for saved chunks , smaller means little higher size of world files and higher means smalleer but little reduced CPS(1 = fastest, 4 = balanced, 6 = vanilla size, 9 = smallest). |

### Commands

Available to ops (level 2) on dedicated servers and always available in singleplayer:

- `/chunking status` - prints worker count, queue depth, governor state, MSPT, compat flags, and stage timings.
- `/chunking workers <count|auto>` - updates the worker thread count live and saves it to config.
- `/chunking reload` - reloads `config/chunking.properties` and applies changes live.

### Keybinds

Rebindable under **Options -> Controls -> Key Binds -> Chunking**:

- `F7` - Show/Hide Performance Overlay
- `F8` - Open Chunking Settings
- `F9` - Reset Performance Stats

## Building

Requires JDK 25 and Gradle:

```bash
gradle clean build
```

The built jar will be in `build/libs/Chunking-2.1.0-MC-26.2-BETA.jar`.

Optional native libraries for x64 are bundled (with ARM64 build support in `.github/workflows/build-natives.yml`). If your CPU or platform isn't supported, Chunking falls back to pure Java automatically.

## Downloads
Curseforge: https://www.curseforge.com/minecraft/mc-mods/chunking

Modrinth: Waiting for review

## License

MIT


