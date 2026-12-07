package dev.diorama.bridge.example;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import dev.diorama.bridge.DioramaBridge;
import dev.diorama.bridge.DioramaClientReadyEvent;
import dev.diorama.bridge.DioramaRadarRequestEvent;
import dev.diorama.bridge.Filters;
import dev.diorama.bridge.Marker;
import dev.diorama.bridge.Namespace;
import dev.diorama.bridge.NamespaceView;
import dev.diorama.bridge.Overlay;
import dev.diorama.bridge.RadarRule;

/**
 * Drives every Diorama Bridge feature from {@code /dioramaexample}, for one player or for everyone
 * ({@code *}), and logs one line per action. Overlays and markers add up per target, by ID, until
 * cleared. Shapes go in the player's current world, or for {@code *} the server's first world.
 *
 * <pre>
 * overlay &lt;player|*&gt; rect &lt;id&gt; &lt;x1&gt; &lt;z1&gt; &lt;x2&gt; &lt;z2&gt; &lt;fillARGB&gt; &lt;outlineARGB&gt; [priority] [label...]
 * overlay &lt;player|*&gt; poly &lt;id&gt; &lt;fillARGB&gt; &lt;outlineARGB&gt; &lt;x,z&gt; &lt;x,z&gt; &lt;x,z&gt; ...
 * overlay &lt;player|*&gt; clear
 * marker &lt;player|*&gt; &lt;id&gt; &lt;x&gt; &lt;y&gt; &lt;z&gt; &lt;icon|-&gt; &lt;rgb&gt; [ttlSeconds] [text...]
 * marker &lt;player|*&gt; clear
 * filter &lt;player|*&gt; blocks &lt;id,...|-&gt; entities &lt;id,...|-&gt; portals &lt;true|false&gt;
 * filter &lt;player|*&gt; clear
 * radar &lt;player|*&gt; all|none|only &lt;name|uuid,...&gt;
 * reset &lt;player|*&gt;      takes away everything this view set (a player sees everyone's again)
 * status &lt;player&gt;
 * </pre>
 */
public final class DioramaBridgeExample extends JavaPlugin implements Listener {
	private static final String USAGE = "/dioramaexample overlay|marker|filter|radar|reset|status <player|*> ...";

	private Namespace namespace;
	private final Map<String, Map<String, Overlay>> overlays = new ConcurrentHashMap<>();
	private final Map<String, Map<String, Marker>> markers = new ConcurrentHashMap<>();

	/** Called by Bukkit. */
	public DioramaBridgeExample() {
	}

	@Override
	public void onEnable() {
		namespace = DioramaBridge.get().namespace(this, "example");
		getServer().getPluginManager().registerEvents(this, this);
	}

	/**
	 * Forgets what this plugin showed a player who left, as the bridge does: their next visit
	 * starts with only what everyone sees.
	 *
	 * @param event the event
	 */
	@EventHandler
	public void onQuit(PlayerQuitEvent event) {
		String key = event.getPlayer().getUniqueId().toString();
		overlays.remove(key);
		markers.remove(key);
	}

	/**
	 * Logs each player whose Diorama says it's ready.
	 *
	 * @param event the event
	 */
	@EventHandler
	public void onReady(DioramaClientReadyEvent event) {
		getLogger().info("diorama ready for " + event.getPlayer().getName() + ": " + event.getClient());
	}

	/**
	 * Grants a radar request when the player has {@code dioramaexample.radar}, by lifting this
	 * plugin's radar rule for them.
	 *
	 * @param event the event
	 */
	@EventHandler
	public void onRadarRequest(DioramaRadarRequestEvent event) {
		Player player = event.getPlayer();
		String asked = event.isEveryone() ? "everyone" : event.getTarget();
		if (player.hasPermission("dioramaexample.radar")) {
			namespace.player(player).radar(RadarRule.showAll());
			getLogger().info("radar request from " + player.getName() + " for " + asked + ": granted, radar for " + player.getName() + ": all");
		} else {
			getLogger().info("radar request from " + player.getName() + " for " + asked + ": denied, no dioramaexample.radar");
		}
	}

	@Override
	public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
		if (args.length < 2) {
			log(sender, "usage: " + USAGE);
			return true;
		}
		try {
			switch (args[0]) {
				case "overlay" -> overlay(sender, args);
				case "marker" -> marker(sender, args);
				case "filter" -> filter(sender, args);
				case "radar" -> radar(sender, args);
				case "reset" -> reset(sender, args);
				case "status" -> status(sender, args);
				default -> log(sender, "usage: " + USAGE);
			}
		} catch (IllegalArgumentException | IllegalStateException e) {
			log(sender, "error: " + e.getMessage());
		}
		return true;
	}

	/** Who a command is for: one online player, or everyone. */
	private record Target(String key, String name, NamespaceView view, World world) {
	}

	private Target target(String name) {
		if (name.equals("*")) {
			return new Target("*", "everyone", namespace.everyone(), Bukkit.getWorlds().get(0));
		}
		Player player = Bukkit.getPlayerExact(name);
		if (player == null) {
			throw new IllegalArgumentException("no player " + name + " online");
		}
		return new Target(player.getUniqueId().toString(), player.getName(), namespace.player(player), player.getWorld());
	}

	private void overlay(CommandSender sender, String[] args) {
		Target target = target(args[1]);
		need(args, 3, "overlay <player|*> rect|poly|clear ...");
		Map<String, Overlay> shown = overlays.computeIfAbsent(target.key(), k -> new LinkedHashMap<>());
		synchronized (shown) {
			switch (args[2]) {
				case "rect" -> {
					need(args, 10, "overlay <player|*> rect <id> <x1> <z1> <x2> <z2> <fillARGB> <outlineARGB> [priority] [label...]");
					Overlay.Builder builder = Overlay.rectangle(args[3], target.world(), integer(args[4]), integer(args[5]), integer(args[6]), integer(args[7]))
						.fill(hex(args[8])).outline(hex(args[9]));
					int labelFrom = 10;
					if (args.length > 10 && isInteger(args[10])) {
						builder.priority(integer(args[10]));
						labelFrom = 11;
					}
					builder.label(rest(args, labelFrom));
					Overlay overlay = builder.build();
					shown.put(overlay.id(), overlay);
				}
				case "poly" -> {
					need(args, 9, "overlay <player|*> poly <id> <fillARGB> <outlineARGB> <x,z> <x,z> <x,z> ...");
					List<Overlay.Point> corners = new ArrayList<>();
					for (int i = 6; i < args.length; i++) {
						String[] xz = args[i].split(",");
						if (xz.length != 2) {
							throw new IllegalArgumentException("corner \"" + args[i] + "\" isn't x,z");
						}
						corners.add(new Overlay.Point(integer(xz[0]), integer(xz[1])));
					}
					Overlay overlay = Overlay.polygon(args[3], target.world(), corners).fill(hex(args[4])).outline(hex(args[5])).build();
					shown.put(overlay.id(), overlay);
				}
				case "clear" -> shown.clear();
				default -> throw new IllegalArgumentException("overlay <player|*> rect|poly|clear ...");
			}
			try {
				target.view().overlays(shown.values());
			} catch (IllegalArgumentException e) {
				// Too many or too big: drop what was just added, so the next command still works.
				if (!args[2].equals("clear")) {
					shown.remove(args[3]);
				}
				throw e;
			}
			log(sender, "overlays for " + target.name() + ": " + shown.size());
		}
	}

	private void marker(CommandSender sender, String[] args) {
		Target target = target(args[1]);
		need(args, 3, "marker <player|*> <id> <x> <y> <z> <icon|-> <rgb> [ttlSeconds] [text...] | marker <player|*> clear");
		Map<String, Marker> shown = markers.computeIfAbsent(target.key(), k -> new LinkedHashMap<>());
		synchronized (shown) {
			if (args[2].equals("clear")) {
				shown.clear();
			} else {
				need(args, 8, "marker <player|*> <id> <x> <y> <z> <icon|-> <rgb> [ttlSeconds] [text...]");
				Marker.Builder builder = Marker.at(args[2], target.world(), integer(args[3]), integer(args[4]), integer(args[5]))
					.icon(args[6].equals("-") ? "" : args[6]).color(hex(args[7]));
				int textFrom = 8;
				if (args.length > 8 && isInteger(args[8])) {
					builder.ttl(integer(args[8]));
					textFrom = 9;
				}
				builder.text(rest(args, textFrom));
				Marker marker = builder.build();
				shown.put(marker.id(), marker);
			}
			try {
				target.view().markers(shown.values());
			} catch (IllegalArgumentException e) {
				if (!args[2].equals("clear")) {
					shown.remove(args[2]);
				}
				throw e;
			}
			log(sender, "markers for " + target.name() + ": " + shown.size());
		}
	}

	private void filter(CommandSender sender, String[] args) {
		Target target = target(args[1]);
		need(args, 3, "filter <player|*> blocks <id,...|-> entities <id,...|-> portals <true|false> | filter <player|*> clear");
		Filters filters;
		if (args[2].equals("clear")) {
			filters = Filters.none();
		} else {
			need(args, 8, "filter <player|*> blocks <id,...|-> entities <id,...|-> portals <true|false>");
			if (!args[2].equals("blocks") || !args[4].equals("entities") || !args[6].equals("portals")) {
				throw new IllegalArgumentException("filter <player|*> blocks <id,...|-> entities <id,...|-> portals <true|false>");
			}
			filters = Filters.builder().hideBlocks(list(args[3])).hideEntities(list(args[5])).hidePortals(bool(args[7])).build();
		}
		target.view().filters(filters);
		log(sender, "filters for " + target.name() + ": blocks " + filters.blocks() + ", entities " + filters.entities() + ", portals " + filters.hidesPortals());
	}

	private void radar(CommandSender sender, String[] args) {
		Target target = target(args[1]);
		need(args, 3, "radar <player|*> all|none|only <name|uuid,...>");
		RadarRule rule;
		String said;
		switch (args[2]) {
			case "all" -> {
				rule = RadarRule.showAll();
				said = "all";
			}
			case "none" -> {
				rule = RadarRule.hideAllPlayers();
				said = "none";
			}
			case "only" -> {
				need(args, 4, "radar <player|*> only <name|uuid,...>");
				List<UUID> players = new ArrayList<>();
				for (String who : list(args[3])) {
					players.add(uuid(who));
				}
				rule = RadarRule.onlyPlayers(players);
				said = "only " + args[3];
			}
			default -> throw new IllegalArgumentException("radar <player|*> all|none|only <name|uuid,...>");
		}
		target.view().radar(rule);
		log(sender, "radar for " + target.name() + ": " + said);
	}

	private void reset(CommandSender sender, String[] args) {
		Target target = target(args[1]);
		overlays.remove(target.key());
		markers.remove(target.key());
		target.view().clear();
		log(sender, "reset " + target.name());
	}

	private void status(CommandSender sender, String[] args) {
		Player player = Bukkit.getPlayerExact(args[1]);
		if (player == null) {
			throw new IllegalArgumentException("no player " + args[1] + " online");
		}
		log(sender, "status " + player.getName() + ": " + DioramaBridge.get().client(player)
			.map(Object::toString)
			.orElse("no Diorama answer (none, older than 0.14.0, or not ready yet)"));
	}

	// Argument parsing

	private static void need(String[] args, int count, String usage) {
		if (args.length < count) {
			throw new IllegalArgumentException("usage: /dioramaexample " + usage);
		}
	}

	private static boolean isInteger(String s) {
		try {
			Integer.parseInt(s);
			return true;
		} catch (NumberFormatException e) {
			return false;
		}
	}

	private static int integer(String s) {
		try {
			return Integer.parseInt(s);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("\"" + s + "\" isn't a whole number");
		}
	}

	/** A colour in hex, with or without 0x or #: AARRGGBB or RRGGBB. */
	private static int hex(String s) {
		String digits = s.startsWith("0x") || s.startsWith("0X") ? s.substring(2) : s.startsWith("#") ? s.substring(1) : s;
		try {
			if (digits.isEmpty() || digits.length() > 8) {
				throw new NumberFormatException();
			}
			return (int) Long.parseLong(digits, 16);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("\"" + s + "\" isn't a hex colour such as 3300FF00");
		}
	}

	private static boolean bool(String s) {
		if (s.equals("true")) {
			return true;
		}
		if (s.equals("false")) {
			return false;
		}
		throw new IllegalArgumentException("\"" + s + "\" isn't true or false");
	}

	/** A comma-separated list; "-" for none. */
	private static List<String> list(String s) {
		return s.equals("-") ? List.of() : Arrays.stream(s.split(",")).filter(part -> !part.isEmpty()).toList();
	}

	private static UUID uuid(String who) {
		try {
			return UUID.fromString(who);
		} catch (IllegalArgumentException e) {
			Player player = Bukkit.getPlayerExact(who);
			if (player == null) {
				throw new IllegalArgumentException("no player " + who + " online, and it isn't a UUID");
			}
			return player.getUniqueId();
		}
	}

	private static String rest(String[] args, int from) {
		return from >= args.length ? "" : String.join(" ", Arrays.copyOfRange(args, from, args.length));
	}

	// Output

	private void log(CommandSender sender, String line) {
		getLogger().info(line);
		if (sender instanceof Player) {
			sender.sendMessage("[DioramaBridgeExample] " + line);
		}
	}
}
