# Far View

A RuneLite plugin that draws low-detail terrain far past the normal draw distance, so you can stand on White Wolf Mountain and see out across the Wilderness. Distant land fades into the sky with a distance haze.

**Status:** early prototype. It compiles, but it hasn't been tested in game yet.

## How it works

- `src/tools/.../TerrainBaker.java` reads the local OSRS game cache and bakes the height and ground color of every overworld tile into `~/.runelite/far-view/terrain.bin`. Only terrain data is used, which isn't encrypted, so no XTEA keys are needed.
- `src/main/.../gpu/` is a copy of RuneLite's GPU plugin from release 1.13.9 (BSD-2 licensed), with these additions:
  - `FarTerrain.java` builds a ring-based LOD mesh around the player (2 tiles per step up close, coarser further out), with skirts to hide cracks between rings, and draws it right after the sky.
  - `farvert.glsl` / `farfrag.glsl` draw that mesh and cut a hole where the detailed scene is drawn.
  - `farfog.glsl` is a distance haze shared by the scene and the far terrain, so the two blend together.
- New config section "Far view": on/off, distance (100 to 1500 tiles, default 500), haze strength.

Like 117 HD, it replaces the GPU plugin, so turn the GPU plugin off while using it.

## Commands

Needs JDK 17 (`JAVA_HOME=/opt/homebrew/opt/openjdk@17` on a Mac with Homebrew).

```
./gradlew bakeTerrain      # bake terrain.bin from the game cache
./gradlew previewTerrain   # top-down PNG of the baked file, to sanity check it
./gradlew run              # start a dev RuneLite client with the plugin, in its own ../dev-home folder
```

`run` logs in with `~/.runelite/credentials.properties`, which RuneLite writes when the Jagex Launcher starts it with `--insecure-write-credentials`.

## Next steps

- Test in game and tune the hole, sink depth and lighting
- Far-away trees and buildings
- Port into 117 HD
