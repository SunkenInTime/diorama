package dev.diorama.test;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.multiplayer.chat.GuiMessage;

/**
 * Shared waypoints with AtomChat installed (opt-in: {@code atomchat}), which takes over the same
 * calls into chat that Diorama puts the "[Add]" link on. The game must get into a world at all
 * (#540), and a shared waypoint from the server, from a player and from a command must still reach
 * chat with its link.
 */
final class AtomChatTest {
	private AtomChatTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		List<String> wrong = new ArrayList<>();
		// As the server says it, the way a server without signed chat passes a player's line on.
		world.getServer().runCommand("tellraw @a {\"translate\":\"chat.type.text\",\"with\":[\"Alex\",\"xaero-waypoint:Old Mine:oM:120:40:-80:6:false:0:Internal-overworld-waypoints\"]}");
		check(context, "Old Mine", "120", wrong);

		// As a player says it in chat.
		context.runOnClient(mc -> mc.player.connection.sendChat("xaero-waypoint:Far Camp:FC:-300:71:412:2:false:0:Internal-overworld-waypoints"));
		check(context, "Far Camp", "-300", wrong);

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

	/** Waits for the waypoint's line in chat and reads the command its "[Add]" link runs. */
	private static void check(ClientGameTestContext context, String name, String x, List<String> wrong) {
		try {
			context.waitFor(mc -> line(mc, name) != null, 200);
		} catch (AssertionError e) {
			wrong.add("no chat line for " + name);
			return;
		}
		String command = context.computeOnClient(mc -> DioramaClientTest.linkIn(line(mc, name).content()));
		if (command == null || !command.startsWith("/diorama waypoint add " + x + " ") || !command.endsWith(" " + name)) {
			wrong.add(name + "'s line has no [Add] link (its link runs " + command + ")");
		}
	}

	private static GuiMessage line(net.minecraft.client.Minecraft mc, String name) {
		for (GuiMessage message : DioramaClientTest.chatMessages(mc)) {
			if (message.content().getString().contains(":" + name + ":")) {
				return message;
			}
		}
		return null;
	}
}
