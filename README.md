# Terrium

Terrium is a Fabric mod for Minecraft 26.3 that makes world generation faster. The chunks it
generates are exactly the chunks vanilla generates from the same seed.

## What it changes

Terrium rewrites the parts of the generator that do most of the work when new chunks are made:
the terrain noise and density functions, aquifers, surface rules, carvers, the climate lookup
that picks biomes, chunk section packing, heightmaps, lighting and the scheduling of generation
tasks. It adds no blocks, items or commands, and it does not change gameplay.

## Requirements

- Minecraft 26.3
- Fabric Loader 0.20.0 or newer
- Java 25

Fabric API is not required.

## Installing

Terrium runs where worlds are generated: put the jar in the `mods` folder of a Fabric server, or
of a Fabric client for singleplayer worlds, where the client's integrated server generates them.
Players joining a server do not need it.

## How it is tested

Every change to the mod is compared with vanilla on the same seeds before it is accepted: the
generated terrain, the finished chunks, the saved chunk data, generation on several worker
threads, and worlds made from data packs. Where vanilla itself can produce more than one result
(the order of decoration steps across worker threads), any result vanilla can produce is
accepted. A change made for speed is accepted only when a paired benchmark measures it faster; a
fix must not make generation slower.

## Compatibility

Terrium is written to load beside other mods without changing their output. If another mod's
world differs when Terrium is installed, that is a bug: please open an issue with both mod lists
and a seed.

### Configuration

On its first start Terrium writes `terrium.json5` to the game's config directory, with every
switch on and a comment for each. The file is JSON5 whose values are all `true` or `false`:
comments and a trailing comma are allowed. Changes take effect at the next start.

- `enabled`: the master switch. `false` applies none of Terrium's changes.
- `terrain`, `noise`, `biomes`, `surface`, `region`, `features`, `lighting`, `save`,
  `scheduling`: one part of generation each. `false` turns that part of Terrium off.

Every switch is `true` by default, and a key left out keeps its default. Turning `region` off
also turns `surface` and `features` off, since their code needs it. `lighting: false` alone
still leaves one light-related change applied, `feature.ChunkSkyLightSourcesMixin`, because it
belongs to `features`. A part that is off runs vanilla's own code, so the world is vanilla's
whatever is switched off. Use the switches to get around a conflict with another mod, or to see
whether a problem comes from Terrium. A malformed file is named in the log and left as it is,
and every switch then stays on; an unknown key is named and ignored.

## Building from source

The published source repository holds:

- `src/main`: the mod's Java source and resources
- `native/libdeflate`: the source of libdeflate's release that the jar's native deflate is built
  from, with its licence
- `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradlew` and `gradle/`: the
  Gradle build, its wrapper, and the checksum of every dependency it resolves

You need JDK 25 and, on any host but x86_64 Linux, the zig version `build.gradle.kts` pins
(`zigVersion`). Then:

```
./gradlew build
```

The jar is written to `build/libs/`. The build compiles libdeflate from `native/libdeflate` with
zig for every platform the mod supports, checks each library against the SHA-256 checksum the
build lists for it, and packs the libraries under `terrium/natives/` with their checksums in
`terrium/natives/SHA256SUMS`. On x86_64 Linux it downloads the pinned zig into the Gradle user home
and checks the download's checksum; elsewhere, pass the path of your copy of that zig version:

```
./gradlew build -Pzig=/path/to/zig
```

With the pinned zig the jar is the release jar, byte for byte. To build without zig, pass
`-Pterrium.withoutNatives`: that jar carries no native library and compresses with the mod's
pure-Java deflate, which gives the same output.

## Licence

MIT, see `LICENSE`. Terrium is written with the help of AI tools.
