package dev.diorama.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A second player with the same mods as the test's own game, for servers a vanilla client can't
 * stay on (FTB's mods turn one away) and for a second player who has to type commands, as joining
 * a party takes. It's this game started again, as it was started, under another name and in a game
 * folder of its own, joining the server straight away and without the tests.
 *
 * <p>It does what it's told through a file: each line added is a command it sends as its player,
 * as if typed with a slash ({@link #command}). {@link Puppet} is the part of it that runs in that
 * game.
 */
final class SecondPlayer implements AutoCloseable {
	/** Options that take a value, and are this player's own. */
	private static final Set<String> OWN = Set.of("--username", "--gameDir", "--quickPlayMultiplayer", "--quickPlaySingleplayer", "--quickPlayPath", "--uuid");

	private final String name;
	private final Process process;
	private final Path commands;
	private final Path folder;
	private final List<String> started;

	private SecondPlayer(String name, Process process, Path commands, Path folder, List<String> started) {
		this.name = name;
		this.process = process;
		this.commands = commands;
		this.folder = folder;
		this.started = started;
	}

	/** Starts the game as {@code name} and waits until the server says they joined. */
	static SecondPlayer join(String name, RealServer server) {
		long joined = joins(server, name);
		SecondPlayer player = start(name, server.port);
		player.waitUntil(() -> joins(server, name) > joined, () -> pause(1000));
		return player;
	}

	/**
	 * Starts the game as {@code name}, joining the server on this machine at {@code port}, and
	 * returns at once: a singleplayer world open to LAN only lets them in while the test waits
	 * ticks. {@link #waitUntil} waits for them.
	 */
	static SecondPlayer start(String name, int port) {
		return launch(name, null, List.of("--quickPlayMultiplayer", "127.0.0.1:" + port));
	}

	/**
	 * Starts the game as {@code name} in a copy of the world saved at {@code save}, opened as
	 * singleplayer, and returns at once. {@link #openToLan} opens it to LAN.
	 */
	static SecondPlayer host(String name, Path save) {
		return launch(name, save, List.of("--quickPlaySingleplayer", save.getFileName().toString()));
	}

	private static SecondPlayer launch(String name, @org.jspecify.annotations.Nullable Path save, List<String> join) {
		String program = ProcessHandle.current().info().command().orElseThrow(() -> new AssertionError("Can't tell how this game was started"));
		String[] started;
		try {
			// Whole, where ProcessHandle's copy of a long command is cut short. Its first part is the program.
			String[] all = Files.readString(Path.of("/proc/self/cmdline")).split(String.valueOf((char) 0));
			started = java.util.Arrays.copyOfRange(all, 1, all.length);
		} catch (IOException e) {
			throw new AssertionError("Can't tell how this game was started", e);
		}
		Path folder;
		Path commands;
		try {
			folder = Files.createTempDirectory("second-player-" + name);
			commands = folder.resolve("commands.txt");
			Files.writeString(commands, "");
			Files.writeString(folder.resolve("options.txt"), "onboardAccessibility:false\nsoundCategory_master:0.0\npauseOnLostFocus:false\n");
			// A game folder that holds the mods, on a loader that takes them from there.
			Path mods = Path.of("mods");
			if (Files.isDirectory(mods)) {
				Files.createDirectories(folder.resolve("mods"));
				try (Stream<Path> jars = Files.list(mods)) {
					for (Path jar : (Iterable<Path>) jars::iterator) {
						if (Files.isRegularFile(jar)) {
							Files.copy(jar, folder.resolve("mods").resolve(jar.getFileName()));
						}
					}
				}
			}
			if (save != null) {
				// Without the lock: the game that saved it may still be holding it.
				org.apache.commons.io.FileUtils.copyDirectory(save.toFile(), folder.resolve("saves").resolve(save.getFileName()).toFile(), file -> !file.getName().equals("session.lock"));
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		List<String> command = new ArrayList<>();
		command.add(program);
		boolean jvm = true;
		for (int i = 0; i < started.length; i++) {
			String argument = started[i];
			if (argument.startsWith("-Dfabric.client.gametest") || argument.startsWith("-Ddiorama.gameshim") || argument.startsWith("-Xmx") || argument.startsWith("-Xms")) {
				continue;
			}
			if (OWN.contains(argument)) {
				i++;
				continue;
			}
			if (jvm && !argument.startsWith("-") && (i == 0 || !Set.of("-cp", "-classpath", "-p", "--module-path", "--add-modules", "--add-opens", "--add-exports").contains(started[i - 1]))) {
				// The main class: this player's own settings go in before it.
				jvm = false;
				command.add("-Xmx2G");
				command.add("-D" + Puppet.PROPERTY + "=" + commands.toAbsolutePath());
			}
			command.add(argument);
		}
		command.addAll(List.of("--username", name, "--gameDir", folder.toAbsolutePath().toString()));
		command.addAll(join);
		Process process;
		try {
			process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(folder.resolve("game.log").toFile()).start();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return new SecondPlayer(name, process, commands, folder, command);
	}

	/**
	 * Waits until {@code joined} says the player is on the server, doing {@code pause} between
	 * looks. If their game stops first, or 15 minutes pass, it's stopped and this throws with its log.
	 */
	void waitUntil(java.util.function.BooleanSupplier joined, Runnable pause) {
		long deadline = System.currentTimeMillis() + 900_000;
		while (!joined.getAsBoolean()) {
			if (!this.process.isAlive() || System.currentTimeMillis() > deadline) {
				String log = this.log();
				this.close();
				throw new AssertionError("The second player " + this.name + " never joined. Started with " + this.started + "\n" + log);
			}
			pause.run();
		}
	}

	private static long joins(RealServer server, String name) {
		return server.console().lines().filter(line -> line.contains(name + " joined the game")).count();
	}

	/** The player sends a command, as if typed after a slash. */
	void command(String command) {
		try {
			Files.writeString(this.commands, command + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** A player hosting ({@link #host}) opens their world to LAN on this port, as Open to LAN does. */
	void openToLan(int port) {
		this.command(Puppet.LAN + port);
	}

	/** A player hosting ({@link #host}) runs a command on their world's server, as its console would. */
	void onServer(String command) {
		this.command(Puppet.SERVER + command);
	}

	/** The player says a line in chat. */
	void say(String line) {
		this.command(Puppet.SAY + line);
	}

	/**
	 * Who this player's own map has from afar, as "name x z" lines: asked of their game, with
	 * {@code pause} between looks. Null if it didn't answer, or can't ({@link Puppet#WORKS}).
	 */
	String farPlayers(Runnable pause) {
		if (!Puppet.WORKS) {
			return null;
		}
		Path answer = this.commands.resolveSibling(Puppet.FAR_FILE);
		try {
			Files.deleteIfExists(answer);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		this.command(Puppet.FAR);
		for (int i = 0; i < 30; i++) {
			pause.run();
			if (Files.exists(answer)) {
				try {
					return Files.readString(answer);
				} catch (IOException e) {
					// Being moved in: look again.
				}
			}
		}
		return null;
	}

	/**
	 * The drawings shared on the server as this player's map has them, as "id owner kind text"
	 * lines: asked of their game, with {@code pause} between looks. Null if it didn't answer, or
	 * can't ({@link Puppet#WORKS}).
	 */
	String drawings(Runnable pause) {
		if (!Puppet.WORKS) {
			return null;
		}
		Path answer = this.commands.resolveSibling(Puppet.DRAWINGS_FILE);
		try {
			Files.deleteIfExists(answer);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		for (int i = 0; i < 30; i++) {
			// Asked again each look: the player's Diorama may not have heard from the server yet.
			this.command(Puppet.DRAWINGS);
			pause.run();
			if (Files.exists(answer)) {
				try {
					String text = Files.readString(answer);
					if (!text.isEmpty()) {
						return text;
					}
				} catch (IOException e) {
					// Being moved in: look again.
				}
			}
		}
		return null;
	}

	/** The player shares a note at a place in the Overworld. */
	void note(double x, double z, String text) {
		this.command(Puppet.NOTE + x + " " + z + " " + text);
	}

	/** The player holds the sneak key down, or lets it go. */
	void sneak(boolean down) {
		this.command(down ? Puppet.SNEAK : Puppet.STAND);
	}

	/** Whether the game is still running: a player turned away by the server is back at the title screen, still running. */
	boolean running() {
		return this.process.isAlive();
	}

	/** The end of what the game printed. */
	String log() {
		try {
			List<String> lines = Files.readAllLines(this.folder.resolve("game.log"));
			return String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
		} catch (IOException e) {
			return "(no log: " + e + ")";
		}
	}

	/** The player leaves: the game is stopped. */
	@Override
	public void close() {
		this.process.destroy();
		try {
			if (!this.process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
				this.process.destroyForcibly();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			this.process.destroyForcibly();
		}
	}

	@Override
	public String toString() {
		return this.name;
	}

	private static void pause(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}
}
