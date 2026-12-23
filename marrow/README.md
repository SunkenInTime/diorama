# Diorama on Marrow

An experimental port of Diorama to [Marrow](https://marrowmc.com), a native mod loader for unmodified Minecraft. Marrow can't load Java mods, so this is the map written again in Blood, Marrow's language, with the drawing done by compute shaders on the graphics card. Minecraft 1.21.1 only.

It shares its files with the Java mod, in the same `diorama/` folder and formats: waypoints, drawings, and the sky view's tiles while the Java mod is at its default angle of 50 degrees, the only one here. Its tiles of the Nether are its own. Its settings start from the Java mod's. What it can't show, like drawings made on a turned map, it leaves in the file as it was.

## What's in it

The minimap, the fullscreen map, caves by height, the Nether under its roof, day and night, saved maps, other dimensions' maps from anywhere, waypoints on the maps and in the world, sharing them in chat, the radar with mob faces, drawings, notes and measuring, the chunk grid, slime chunks, spawn spots, settings, and saving the view as an image.

Not ported: filling the map from the world save, waypoint folders and import, the [Add] link in chat, portal markers, radar categories, choosing keys, turning the map's camera, the web map, sharing drawings, and other Minecraft versions. Create, FTB Chunks, Waystones and the addon API are Java mods, so they can't exist here.

The map keeps the 32 by 32 chunks around you, so past a render distance of 15 the edges are left out.

## Where things are

| | |
| --- | --- |
| `mod/lib.blood` | The frame: what happens in which order, keys, the minimap, pins in the world. |
| `mod/intake.blood` | Taking changed chunks in, on a worker thread. |
| `mod/chart.blood`, `mod/store.blood` | Which tiles there are, which need drawing, loading and saving them. |
| `mod/card.blood`, `mod/assets/diorama/shaders/` | The graphics card's copy of the world, and the shaders that draw tiles and views from it. |
| `mod/screen.blood`, `pins`, `sketch`, `radar`, `prefs`, `widgets` | The fullscreen map and what's on it. |
| `mod/bake/`, `mod/tiles.blood` | The processor's tile baker, for cards without OpenGL 4.5. The same picture as `TileBaker.java`. |
| `mod/assets/diorama/looks/` | Every vanilla block's colours and shape and every biome's colours, dumped from Diorama on that version. Named by Marrow's version code. |
| `bench/` | Bakes tiles dumped from the Java version on the processor, compares every pixel and times it. |

## Building

It needs [our fork of Marrow](https://github.com/SunkenInTime/marrow/tree/diorama). Stock Marrow has no compute shaders, files or worker threads for mods. You also need Blood 0.0.19 on `PATH`, JDK 25 and Clang.

```sh
git clone -b diorama https://github.com/SunkenInTime/marrow && cd marrow
blood --db /tmp/marrow-db build cli.main --opt=2 -o marrow
blood --db /tmp/marrow-db build runtime --cdylib --opt=2 -o packages/runtime/build/libmarrow.so
./host/src/build-core.sh
./marrow fuse --compile path/to/diorama/marrow/mod -o diorama.clot --mc 1.21.1 --sdk . --no-vessel-patches
```

Then start vanilla 1.21.1 with `-javaagent:host/build/marrow-agent-core.jar -Dmarrow.mc=1.21.1 -Dmarrow.dll=<libmarrow.so> -Dmarrow.clot=<diorama.clot> -Dmarrow.mvmap=<from marrow mvmap dump>`.

`M` opens the map, `B` adds a waypoint, `U` lists them, `=` and `-` zoom, `C` switches to caves, `L` changes day and night, and holding `Z` enlarges the minimap.
