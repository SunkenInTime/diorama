package dev.diorama.test;

//? if fabric {
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.Minecraft;

/**
 * The part of a {@link SecondPlayer} that runs in its game: while the game was started with a
 * commands file, each line added to that file is sent as a command once the player is on a
 * server, but {@link #SNEAK} and {@link #STAND}, which hold the sneak key down and let it go, as the
 * player would, and a line that starts with {@link #SAY}, whose rest the player says in chat. In any other game, the tests' own included, it does nothing.
 */
public final class Puppet implements ClientModInitializer {
	static final String PROPERTY = "diorama.test.puppet";
	static final String SNEAK = "+sneak";
	static final String STAND = "-sneak";
	static final String SAY = "+say ";
	/** Writes the players this game's map has from afar to {@link #FAR_FILE} beside the commands file. */
	static final String FAR = "+far";
	static final String FAR_FILE = "far.txt";
	/** Writes the drawings shared on the server, as this game has them, to {@link #DRAWINGS_FILE}: "id owner kind text" lines. */
	static final String DRAWINGS = "+drawings";
	static final String DRAWINGS_FILE = "drawings.txt";
	/** {@code +note <x> <z> <text>}: shares a note at a place in the Overworld, on the ground at y 64. */
	static final String NOTE = "+note ";
	/** {@code +lan <port>}: opens this game's singleplayer world to LAN on a port, letting in players without accounts. */
	static final String LAN = "+lan ";
	/** {@code +server <command>}: runs a command on this game's own server, as its console would. */
	static final String SERVER = "+server ";
	/** Whether the second player does what it's told here: only on Fabric. */
	static final boolean WORKS = true;
	private static volatile boolean sneaking;

	@Override
	public void onInitializeClient() {
		String file = System.getProperty(PROPERTY);
		if (file == null) {
			return;
		}
		Path commands = Path.of(file);
		// Held each tick, before the player's input reads it: nothing on this game's screen presses keys.
		net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.START_CLIENT_TICK.register(mc -> {
			if (sneaking) {
				mc.options.keyShift.setDown(true);
			}
		});
		Thread reader = new Thread(() -> {
			int sent = 0;
			while (true) {
				try {
					Thread.sleep(250);
					List<String> lines = Files.readAllLines(commands);
					Minecraft mc = Minecraft.getInstance();
					while (sent < lines.size() && mc.getConnection() != null && mc.player != null) {
						String command = lines.get(sent++);
						if (command.equals(FAR)) {
							mc.execute(() -> far(mc, commands.resolveSibling(FAR_FILE)));
							continue;
						}
						if (command.equals(DRAWINGS)) {
							mc.execute(() -> drawings(commands.resolveSibling(DRAWINGS_FILE)));
							continue;
						}
						if (command.startsWith(NOTE)) {
							String[] parts = command.substring(NOTE.length()).split(" ", 3);
							mc.execute(() -> note(Double.parseDouble(parts[0]), Double.parseDouble(parts[1]), parts[2]));
							continue;
						}
						if (command.startsWith(SERVER)) {
							mc.execute(() -> onServer(mc, command.substring(SERVER.length())));
							continue;
						}
						if (command.startsWith(LAN)) {
							int port = Integer.parseInt(command.substring(LAN.length()).strip());
							mc.execute(() -> openToLan(mc, port));
							continue;
						}
						if (command.equals(SNEAK) || command.equals(STAND)) {
							sneaking = command.equals(SNEAK);
							mc.execute(() -> mc.options.keyShift.setDown(sneaking));
							continue;
						}
						mc.execute(() -> {
							if (mc.getConnection() == null) {
								return;
							}
							if (command.startsWith(SAY)) {
								mc.getConnection().sendChat(command.substring(SAY.length()));
							} else {
								mc.getConnection().sendCommand(command);
							}
						});
					}
				} catch (IOException e) {
					// Being written: read again.
				} catch (InterruptedException e) {
					return;
				}
			}
		}, "diorama-test-puppet");
		reader.setDaemon(true);
		reader.start();
	}

	private static void drawings(Path file) {
		StringBuilder text = new StringBuilder();
		for (dev.diorama.drawing.Drawing drawing : dev.diorama.drawing.ServerDrawings.in("minecraft:overworld")) {
			text.append(drawing.id).append(' ').append(drawing.ownerName).append(' ').append(drawing.kind).append(' ').append(drawing.text).append('\n');
		}
		try {
			Path written = file.resolveSibling(DRAWINGS_FILE + ".new");
			Files.writeString(written, text);
			Files.move(written, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			// Asked again.
		}
	}

	/** Opens the world to LAN as Open to LAN does. The test's players have no accounts, so it lets in players without one. */
	private static void openToLan(Minecraft mc, int port) {
		net.minecraft.server.MinecraftServer server = mc.getSingleplayerServer();
		if (server == null) {
			return;
		}
		server.execute(() -> {
			server.setUsesAuthentication(false);
			// One of the two is this version's: the game mode went from the command in 26.x.
			server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "publish true " + port);
			server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "publish true creative " + port);
		});
	}

	private static void onServer(Minecraft mc, String command) {
		net.minecraft.server.MinecraftServer server = mc.getSingleplayerServer();
		if (server != null) {
			server.execute(() -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command));
		}
	}

	/** Shares a note as the player would: among their own first, then on the server. */
	private static void note(double x, double z, String text) {
		dev.diorama.drawing.DrawingStore store = dev.diorama.drawing.DrawingStore.get();
		if (store == null) {
			return;
		}
		dev.diorama.drawing.Drawing note = new dev.diorama.drawing.Drawing(dev.diorama.drawing.Drawing.Kind.NOTE, "minecraft:overworld", 0xFFFFFF55,
			new double[] {dev.diorama.Projection.u(x, z), dev.diorama.Projection.v(x, 64, z)}, text);
		store.add(note);
		dev.diorama.drawing.ServerDrawings.share(note);
	}

	/** One line a player the map has from afar: their name, x and z. Written whole, then moved in place. */
	private static void far(Minecraft mc, Path file) {
		if (mc.level == null) {
			return;
		}
		StringBuilder text = new StringBuilder();
		for (net.minecraft.client.player.RemotePlayer player : dev.diorama.TrackedPlayers.unloaded(mc.level)) {
			text.append(player.getScoreboardName()).append(' ').append(player.blockPosition().getX()).append(' ').append(player.blockPosition().getZ()).append('\n');
		}
		try {
			Path written = file.resolveSibling(FAR_FILE + ".new");
			Files.writeString(written, text);
			Files.move(written, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			// Asked again.
		}
	}
}
//?} else {
/*final class Puppet {
	static final String PROPERTY = "diorama.test.puppet";
	static final String SNEAK = "+sneak";
	static final String STAND = "-sneak";
	static final String SAY = "+say ";
	static final String FAR = "+far";
	static final String FAR_FILE = "far.txt";
	static final String DRAWINGS = "+drawings";
	static final String DRAWINGS_FILE = "drawings.txt";
	static final String NOTE = "+note ";
	static final String LAN = "+lan ";
	static final String SERVER = "+server ";
	static final boolean WORKS = false;
}
*///?}
