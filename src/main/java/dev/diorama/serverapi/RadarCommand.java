package dev.diorama.serverapi;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * {@code /diorama radar request [player]}: asks the server's plugin to show the player someone, or
 * everyone, on the radar ({@link ServerRadar#request}). The plugin decides, by a permission or
 * whatever it likes, and answers with a new rule or not at all. Built with Brigadier alone, so it
 * goes in either loader's client commands, beside {@code /diorama waypoint}.
 */
public final class RadarCommand {
	private RadarCommand() {
	}

	public static <S> void register(CommandDispatcher<S> dispatcher) {
		dispatcher.register(LiteralArgumentBuilder.<S>literal("diorama")
			.then(LiteralArgumentBuilder.<S>literal("radar")
				.then(LiteralArgumentBuilder.<S>literal("request")
					.executes(context -> request(""))
					.then(RequiredArgumentBuilder.<S, String>argument("player", StringArgumentType.word())
						.executes(context -> request(StringArgumentType.getString(context, "player")))))));
	}

	private static int request(String player) {
		String key;
		if (!ServerApi.serverTakes("radar_request")) {
			key = "diorama.radar_request.unsupported";
		} else if (!ServerRadar.request(player)) {
			key = "diorama.radar_request.wait";
		} else {
			key = player.isEmpty() ? "diorama.radar_request.sent_all" : "diorama.radar_request.sent";
		}
		say(Component.translatable(key, player));
		return 1;
	}

	private static void say(Component message) {
		Minecraft mc = Minecraft.getInstance();
		//? if >=26.1 {
		mc.gui.hud.getChat().addClientSystemMessage(message);
		//?} else {
		/*mc.gui.getChat().addMessage(message);
		*///?}
	}
}
