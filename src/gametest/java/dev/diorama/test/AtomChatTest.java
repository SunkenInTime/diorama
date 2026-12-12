package dev.diorama.test;

import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointShare;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.network.chat.Component;

/**
 * Shared waypoints with AtomChat installed (opt-in: {@code atomchat}), which takes over the calls
 * into chat that Diorama puts the "[Add]" link on, and keeps its own copy of each line to draw in
 * a window of its own. The game must get into a world at all (#540), and a shared waypoint from the
 * server, from a player and from a command must have its link both in chat and in AtomChat's copy.
 */
final class AtomChatTest {
	private AtomChatTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		List<String> wrong = new ArrayList<>();
		// As the server says it, the way a server without signed chat passes a player's line on.
		world.getServer().runCommand("tellraw @a {\"translate\":\"chat.type.text\",\"with\":[\"Alex\",\"xaero-waypoint:Old Mine:oM:120:40:-80:6:false:0:Internal-overworld-waypoints\"]}");
		check(context, "Old Mine", "120", wrong);

		// As a player says it in chat, in Xaero's format and in the line Diorama's "Share in chat" sends.
		context.runOnClient(mc -> mc.player.connection.sendChat("xaero-waypoint:Far Camp:FC:-300:71:412:2:false:0:Internal-overworld-waypoints"));
		check(context, "Far Camp", "-300", wrong);
		Waypoint fort = new Waypoint("River Fort", 240, 68, -96, "minecraft:overworld", Waypoint.PALETTE[3]);
		context.runOnClient(mc -> mc.player.connection.sendChat(WaypointShare.format(fort).orElseThrow()));
		check(context, "River Fort", "240", wrong);

		// As a command says it for someone: a line with a sender and no signature.
		world.getServer().runCommand("say xaero-waypoint:Tower:T:55:90:-12:6:false:0:Internal-overworld-waypoints");
		check(context, "Tower", "55", wrong);

		// A plain line from the server, with no player in it.
		world.getServer().runCommand("tellraw @a \"xaero-waypoint:Dock:D:8:63:9:6:false:0:Internal-overworld-waypoints\"");
		check(context, "Dock", "8", wrong);

		//? if >=1.21.9 {
		context.setScreen(() -> new net.minecraft.client.gui.screens.ChatScreen("", false));
		//?} else {
		/*context.setScreen(() -> new net.minecraft.client.gui.screens.ChatScreen(""));
		*///?}
		context.waitTicks(30);
		context.takeScreenshot("atomchat-01-chat-open");
		context.setScreen(() -> null);
		if (!wrong.isEmpty()) {
			throw new AssertionError("Shared waypoints with AtomChat: " + String.join("; ", wrong));
		}
	}

	/**
	 * On a real server (opt-in: {@code atomchat-server}): another player shares a waypoint in chat,
	 * with the line Diorama's "Share in chat" sends. AtomChat takes another player's line where it's
	 * handed to chat, not where chat adds it. On Fabric, where the second player can be told what to
	 * say.
	 */
	static void server(ClientGameTestContext context) {
		//? if !fabric {
		/*if (true) {
			throw new AssertionError("atomchat-server runs on Fabric nodes: the second player only takes lines to say there");
		}
		*///?}
		if (System.getenv("DIORAMA_REAL_SERVER") == null) {
			throw new AssertionError("atomchat-server needs a real server: run it with --env DIORAMA_REAL_SERVER=1");
		}
		List<String> wrong = new ArrayList<>();
		try (RealServer server = RealServer.start(false)) {
			server.join(context);
			try (SecondPlayer alice = SecondPlayer.join("Alice", server)) {
				Waypoint shared = new Waypoint("Alice's base", 240, 68, -96, "minecraft:overworld", Waypoint.PALETTE[3]);
				alice.say(WaypointShare.format(shared).orElseThrow());
				check(context, "Alice's base", "240", wrong);
				context.takeScreenshot("atomchat-server-01-another-player-shares");
			}
			RealServer.leave(context);
		}
		if (!wrong.isEmpty()) {
			throw new AssertionError("A shared waypoint from another player with AtomChat: " + String.join("; ", wrong));
		}
	}

	/**
	 * Waits for the waypoint's line in chat and reads the command its "[Add]" link runs, there and
	 * in the copy AtomChat keeps for its own window.
	 */
	private static void check(ClientGameTestContext context, String name, String x, List<String> wrong) {
		try {
			context.waitFor(mc -> line(mc, name) != null, 1200);
		} catch (AssertionError e) {
			wrong.add("no chat line for " + name);
			return;
		}
		context.waitTicks(5);
		String command = context.computeOnClient(mc -> DioramaClientTest.linkIn(line(mc, name).content()));
		if (!adds(command, name, x)) {
			wrong.add(name + "'s line in chat has no [Add] link (its link runs " + command + ")");
		}
		String copied = context.computeOnClient(mc -> atomChatLink(name));
		if (!adds(copied, name, x)) {
			wrong.add(name + "'s line in AtomChat's window has no [Add] link (" + copied + ")");
		}
	}

	private static boolean adds(String command, String name, String x) {
		return command != null && command.startsWith("/diorama waypoint add " + x + " ") && command.endsWith(" " + name);
	}

	private static GuiMessage line(Minecraft mc, String name) {
		for (GuiMessage message : DioramaClientTest.chatMessages(mc)) {
			if (message.content().getString().contains(name)) {
				return message;
			}
		}
		return null;
	}

	/** The command the link runs in the body AtomChat draws for the line with this name. */
	private static String atomChatLink(String name) {
		try {
			Class<?> store = Class.forName("com.atom.chat.chat.ChatStore");
			Object instance = store.getMethod("get").invoke(null);
			Field messages = store.getDeclaredField("messages");
			messages.setAccessible(true);
			List<?> copies;
			synchronized (instance) {
				copies = new ArrayList<>((List<?>) messages.get(instance));
			}
			String found = "AtomChat kept no line for it";
			for (Object copy : copies) {
				Field contentRich = copy.getClass().getDeclaredField("contentRich");
				contentRich.setAccessible(true);
				Component body = (Component) contentRich.get(copy).getClass().getMethod("toText").invoke(contentRich.get(copy));
				if (body.getString().contains(name)) {
					String command = DioramaClientTest.linkIn(body);
					if (command != null) {
						return command;
					}
					found = "its body is " + body.getString();
				}
			}
			return found;
		} catch (ClassNotFoundException e) {
			throw new AssertionError("DIORAMA_TESTS=atomchat needs AtomChat installed (--mods atomchat)");
		} catch (ReflectiveOperationException e) {
			throw new AssertionError("AtomChat's copy of chat can't be read: " + e);
		}
	}
}
