package dev.diorama.mixin;

import dev.diorama.waypoint.WaypointShare;
import net.minecraft.client.multiplayer.chat.ChatListener;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * A line from the server, or what a command says, that carries a shared waypoint gets its "[Add]"
 * link as chat's listener takes it: a chat mod that keeps its own copy of each line (E33Chat)
 * copies it there, and has to find the link on it. A player's line gets its link in
 * {@link ChatComponentMixin}, after Minecraft has checked it against its signature.
 *
 * <p>The link goes on inside the listener, not where the packet handler calls it, because chat
 * mods (AtomChat) redirect those calls, and a hook on a redirected call stops the game from
 * starting (#540). The priority puts it ahead of E33Chat's hooks at the start of the same methods
 * (500), so E33Chat copies the line with its link.
 */
@Mixin(value = ChatListener.class, priority = 400)
public abstract class ChatListenerMixin {
	@ModifyVariable(method = "handleSystemMessage", at = @At("HEAD"), argsOnly = true)
	//? if >=26.1 {
	private Component diorama$linkSharedWaypoint(Component content) {
		return WaypointShare.withAddLinkOnArrival(content);
	}
	//?} else {
	/*// The same method shows a line above the hotbar, where nothing can be clicked.
	private Component diorama$linkSharedWaypoint(Component content, Component same, boolean overlay) {
		return overlay ? content : WaypointShare.withAddLinkOnArrival(content);
	}
	*///?}

	// What a command like /say sends: a line with a sender and no signature.
	@ModifyVariable(method = "handleDisguisedChatMessage", at = @At("HEAD"), argsOnly = true)
	private Component diorama$linkSharedWaypointSaid(Component message) {
		return WaypointShare.withAddLinkOnArrival(message);
	}
}
