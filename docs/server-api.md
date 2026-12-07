# Driving Diorama from a server plugin

A Spigot, Paper or Folia server can't run Diorama: it's a mod, and those servers load plugins. A plugin can still tell every player who has Diorama what to show on their map, over Diorama's plugin channel:

- **Overlays**: coloured rectangles and polygons painted on the ground, like land claims. A WorldGuard region green for its owner, red where entry is denied.
- **Filters**: blocks and mobs the map and the radar leave out, such as spawners, creepers or portals.
- **Markers**: the server's own markers, which players can't edit or delete, such as an event or a shop.
- **Radar**: which other players the radar shows: all of them, none, or only the ones the plugin lists.

Diorama 0.14.0 and later take these, on every version and loader it runs on. Players with an older Diorama, or without it, see nothing different, and nothing on their side breaks.

You can use the **Diorama Bridge** plugin, which does the channel for you and gives other plugins a Java API, or send the messages yourself. Both are described below.

These are map settings, not anti-cheat. Diorama follows them, but a modified client can ignore them, as it can ignore every rule a server gives a minimap. To keep players from seeing something, don't send it to them.

## With the bridge plugin

Put `diorama-bridge-<version>.jar` in the server's `plugins` folder. It needs no configuration, and it runs on Spigot, Paper and Folia from Minecraft 1.20.1 on.

Then, in your plugin, depend on it (`depend: [DioramaBridge]` or `softdepend` in `plugin.yml`), compile against the same jar (`compileOnly`), and use `DioramaBridge.get()`:

```java
DioramaBridge diorama = DioramaBridge.get();
Namespace regions = diorama.namespace(this, "regions");

// What one player sees: the bridge sends it once their Diorama is ready, and again after they rejoin.
regions.player(player).overlays(List.of(
    Overlay.rectangle("spawn", world, -50, -50, 50, 50)
        .fill(0x3300FF00)       // ARGB: 20% green
        .outline(0xCC00FF00)
        .label("Spawn (yours)")
        .build()));

// A polygon goes through its corner blocks, in order.
regions.player(player).overlays(List.of(
    Overlay.polygon("claim", world, List.of(new Overlay.Point(0, 0), new Overlay.Point(40, 0), new Overlay.Point(0, 40)))
        .fill(0x33FF0000).priority(10).build()));

// What everyone sees, unless a player has their own in this namespace.
Namespace events = diorama.namespace(this, "events");
events.everyone().markers(List.of(
    Marker.at("raid", world, 120, 64, -300).icon("diorama:danger").color(0xFF3030).text("Raid").build()));
events.everyone().filters(Filters.builder().hideBlocks("minecraft:spawner").hidePortals(true).build());

// Radar: only these players (a collection of UUIDs) show on this player's minimap.
regions.player(player).radar(RadarRule.onlyPlayers(friends));
```

Each call replaces everything that namespace showed of that kind, for that player or for everyone. An empty list, `Filters.none()` or `RadarRule.showAll()` takes it away. A player's own state in a namespace replaces the namespace's `everyone()` state of the same kind for them, even when it's empty. `clear()` takes away every kind a view set: on `everyone()` the namespace then shows nothing but players' own state, and on one player they see the namespace's `everyone()` state again. Namespaces are your plugin's own: two plugins can't use the same one, and your plugin gets the same one each time it asks.

Each call checks its arguments and throws `IllegalArgumentException` right away when something is off the limits below, such as a label over 64 characters or a message over Bukkit's 32,766 bytes, rather than the message being dropped later. `ttl(...)` takes seconds or a `Duration`, up to a day.

The bridge sends a player's state when it changes, at most 10 times a second per kind and namespace (changes in between are sent together), and again whenever their client says it's ready. It forgets a player's own state when they leave. When your plugin is disabled, everything its namespaces showed is taken away.

- `diorama.client(player)` says whether the player's Diorama takes these messages, which version it is, and which of the features below it has.
- `DioramaClientReadyEvent` fires when a player's Diorama says it's ready, after they join. State you set in it is sent with the rest of theirs.
- `DioramaRadarRequestEvent` fires when a player asks to see other players on the radar (the `/diorama radar request` command). `getTarget()` is the name they asked for, or empty for everyone. Check a permission, then send them a new `RadarRule`.

Both events fire on the thread the server hands the bridge its plugin messages on, and are asynchronous when that isn't the main thread.

The bridge sends from its own thread and never uses the server's scheduler, so the API can be called from any thread, on Folia too.

The repository's `bridge-example/` folder is a working example: a plugin that sets each kind from one command, `/dioramaexample`, for a player or for everyone (`*`), and grants radar requests to players with `dioramaexample.radar`.

## The protocol

To send the messages yourself, without the bridge. Everything is on the plugin channel `diorama:share`, which Diorama's own server half uses too.

A client with Diorama registers the channel as it joins (Bukkit's `PlayerRegisterChannelEvent`). Only then can the server send on it.

### Encoding

Big-endian, as Java's `DataOutputStream` writes:

| Type | Bytes |
| --- | --- |
| `u8`, `u16` | unsigned, 1 and 2 bytes |
| `int`, `long` | signed, 4 and 8 bytes |
| `utf` | `u16` length, then that many bytes of Java's modified UTF-8 (`DataOutputStream.writeUTF`) |
| `entry` | `u16` length, then that many bytes. A client reads the fields it knows from the start of an entry and skips the rest, so later versions can add fields at the end |

Every message starts with a `u8` kind, then an empty `utf` (two zero bytes). An older Diorama reads that empty string as a dimension it isn't in and drops the message, so these messages are safe to send to any Diorama. Bukkit refuses a message over 32,766 bytes.

A namespace is 1 to 32 characters of `a-z 0-9 _ . -`, an ID 1 to 64 characters of anything. Dimensions are written as the game names them: `minecraft:overworld`, `minecraft:the_nether`, or a world's key on Bukkit (`World.getKey()`). A TTL is in seconds from when the client gets the message, at most 86,400; 0 means until the namespace sends again or the player leaves. Sending the same thing again starts its time over.

A message of one of the four kinds below replaces everything its namespace showed of that kind. Each kind keeps up to 32 namespaces; a client ignores messages for more.

### Hello: kind 9

Both ways. The server sends it first, once the client has registered the channel:

```
u8   9
utf  ""
u16  version          1
u16  count
utf  feature × count  what the server takes from clients: "radar_request"
long instance         optional: a number new each time the plugin starts
```

A client that heard a hello with another `instance` before, on the same connection, forgets everything the plugin sent it: a plugin being disabled or reloaded can't send anything as it goes, so its next start's hello takes it away. Leave `instance` out if your plugin keeps state across restarts.

A Diorama that has this protocol answers with the same kind:

```
u8   9
utf  ""
u16  version          1
utf  diorama          Diorama's version, such as "0.14.0"
u16  count
utf  feature × count  "overlays", "filters", "markers", "radar", "radar_request"
```

A client that registered the channel and never answers is an older Diorama. A client can take every kind below without a hello first; it's there for the server to know what the client has.

### Overlays: kind 10

```
u8    10
utf   ""
utf   namespace
u16   count            up to 256
entry overlay × count
```

A namespace's polygons have up to 4,096 corners between them; a client drops a message with more.

Each overlay:

```
utf   id
utf   dimension
u8    shape            0: rectangle, 1: polygon
      rectangle:       int x1, int z1, int x2, int z2   corner blocks, both inside
      polygon:         u16 n (3 to 256), then n × (int x, int z)   corner blocks, as WorldGuard's polygonal regions
int   fill             ARGB; alpha 0 for no fill
int   outline          ARGB; alpha 0 for no outline
int   priority         higher is painted over lower
int   ttl
utf   label            up to 64 characters; empty for none
```

Diorama paints an overlay on the ground it covers, on the minimap and the full map, the way it paints land claims: under fog of war and on the surface view only. Where overlays cover the same block, the one with the highest priority shows; between equal priorities, the namespace later in alphabetical order, then the one later in its message. A block is inside a polygon when it's inside or on its edge, as WorldGuard counts it. The label shows in the full map's tooltip over the overlay.

### Filters: kind 11

```
u8   11
utf  ""
utf  namespace
u16  count, then utf block × count     up to 256: "minecraft:spawner", or a tag, "#minecraft:portals"
u16  count, then utf entity × count    up to 256: "minecraft:creeper", or a tag, "#minecraft:raiders"
u16  count, then utf flag × count      "hide_portals"
```

The map leaves the blocks out as if they were air, and the radar leaves the entities out. `hide_portals` leaves out Nether portals, End portals and End gateways, and the pins Diorama puts on portals. IDs and flags a client doesn't know are skipped. Every namespace's filters apply together. The map keeps what it draws, as it does any change to the world: land near the player is drawn again without the hidden blocks at once, land farther away when the player next comes near it, and land drawn while a filter was on stays that way until then after the filter goes.

### Markers: kind 12

```
u8    12
utf   ""
utf   namespace
u16   count            up to 256
entry marker × count
```

Each marker:

```
utf   id
utf   dimension
int   x, int y, int z  the block a player would stand in there, as a waypoint is placed
int   color            RGB, for a dot or a missing icon
utf   icon             empty for a dot; else a waypoint icon such as "diorama:danger", from any resource pack's assets/<namespace>/textures/waypoint_icons/<path>.png
utf   text             up to 32 characters; empty for none
int   ttl
```

Markers show on the minimap and the full map, with their text on the full map. Players can't edit or delete them.

### Radar: kind 13

```
u8   13
utf  ""
utf  namespace
u8   mode             0: no rule, 1: hide every player, 2: only these players
u16  count, then (long most, long least) × count   up to 1,024 player UUIDs, for mode 2
```

The strictest rule wins. Any namespace hiding every player hides them; otherwise a player shows only if every namespace with a list has them. With `radar-allowed=false` on a Diorama server, or Xaero's fair-play chat code, the radar shows nobody whatever these say, and a player's own settings can only hide more.

### Radar request: kind 14

Client to server, only to a server whose hello listed `radar_request`, at most once every 2 seconds:

```
u8   14
utf  ""
utf  player           whom they ask to see; empty for everyone
```

The server decides: check a permission, then send a radar message, or don't.

### When the player leaves

A client forgets everything a server sent it when it leaves, and when a proxy moves it to another server. The server sends it all again after the next hello.
