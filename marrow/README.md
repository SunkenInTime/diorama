# Diorama on Marrow

An experimental port of Diorama's sky-view map to [Marrow](https://marrowmc.com), a native mod loader for unmodified Minecraft. Marrow can't load Java mods, so this is a rewrite of the map engine in [Blood](https://github.com/anomalyco/blood), Marrow's language.

- `mod/bake/` is the tile baker, ported from `TileBaker.java`: the same picture, worked out a different way.
- `mod/` is the mod: it follows the chunks around the player, bakes tiles on worker threads and draws the minimap and fullscreen map.
- `bench/` bakes tiles dumped from the Java version, compares every pixel and times it.
