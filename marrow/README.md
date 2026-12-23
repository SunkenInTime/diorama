# Diorama on Marrow

An experimental port of Diorama's map to [Marrow](https://marrowmc.com), a native mod loader for unmodified Minecraft. Marrow can't load Java mods, so this is the map engine written again in [Blood](https://github.com/anomalyco/blood), Marrow's language.

Works: the minimap, and a fullscreen map you can drag and zoom, for the sky view on Minecraft 1.21.1, tested on Linux. It keeps the 32 by 32 chunks around you, so past a render distance of 15 the edges are left out. The rest of Diorama isn't here: caves and the Nether's view, saving the map, waypoints, the radar, drawings, claims, settings.

| | |
| --- | --- |
| `mod/bake/` | The tile baker. The same picture as `TileBaker.java` draws, worked out another way. |
| `mod/` | The mod: follows the chunks around the player, bakes tiles on worker threads, draws the maps. |
| `mod/assets/diorama/looks/` | Every vanilla block's colours and shape and every biome's colours, dumped from Diorama on that version, by the game's own ids. Named by Marrow's version code. |
| `bench/` | Bakes tiles dumped from the Java version, compares every pixel and times it. |
| `host-changes.patch` | What Marrow itself needs, on top of its commit `217d014d`. |

## Building

You need Blood 0.0.19 on `PATH`, JDK 25 and Clang.

```sh
git clone https://github.com/MarrowMC/marrow && cd marrow
git checkout 217d014d && git apply path/to/diorama/marrow/host-changes.patch
blood --db /tmp/marrow-db build cli.main --opt=2 -o marrow
blood --db /tmp/marrow-db build runtime --cdylib --opt=2 -o packages/runtime/build/libmarrow.so
./host/src/build-core.sh
./marrow fuse --compile path/to/diorama/marrow/mod -o diorama.clot --mc 1.21.1 --sdk .
```

Then start vanilla 1.21.1 with `-javaagent:host/build/marrow-agent-core.jar -Dmarrow.mc=1.21.1 -Dmarrow.dll=<libmarrow.so> -Dmarrow.clot=<diorama.clot> -Dmarrow.mvmap=<from marrow mvmap dump>`.

`M` opens the map, `=` and `-` zoom the minimap.

## What the host changes are for

- Marrow only copied chunks to native code while its own terrain renderer was on, so `WorldRead` answered air to every other mod on 1.21.1. It now does for a mod that subscribes to `.ChunkLoad`, biomes included.
  The mirror also gives chunks back as they unload, and doesn't store sections of nothing but air. It has room for 16,384 sections, which one screenful of sky used to fill: after a long trip the map stopped growing.
- Sections reach mods as fast as the game loads them. The runtime took 16 a frame while the host sent 32, and sections waiting for their first send queued behind repeats.
- `WorldRead.column_generations` and `read_section` read a chunk in a few calls, not one a block. A section's revision only moves when its blocks or biomes do, not its light.
- `UiV2.sprite_upload` lets a mod draw a picture it made, and changing one sends only that picture to the graphics card, not the 16 MB atlas layer it's in. `UiV2.pixel_scale` says how big a GUI pixel is.
- `Core.run_job` runs a mod's function on a worker thread, with no access to the game.
- Mods see the mouse wheel. The game polls it after the HUD is drawn, and the end of the frame threw it away.
- `WorldWrite.open_screen` works for the local player.
