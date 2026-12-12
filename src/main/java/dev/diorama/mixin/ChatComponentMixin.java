package dev.diorama.mixin;

import dev.diorama.waypoint.WaypointShare;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * A chat line that carries a shared waypoint gets an "[Add]" link on the end as chat adds it. The
 * link is part of the line, so it hides, trims and gets deleted with it, and Minecraft's own checks
 * (hidden chat, blocked players, filtered words) still decide whether the line shows at all. A
 * signed message's signature, trust tag and chat report entry are untouched; the chat log and
 * copied lines include the "[Add]".
 *
 * <p>The priority puts the link on before chat mods that copy each line at the start of the same
 * method (E33Chat, AtomChat: 500) take their copy. Lines from the server and from commands get
 * theirs earlier, in {@link ChatListenerMixin}.
 */
@Mixin(value = ChatComponent.class, priority = 400)
public abstract class ChatComponentMixin {
	//? if >=26.1 {
	@ModifyVariable(method = "addMessage", at = @At("HEAD"), argsOnly = true)
	//?} else {
	/*// The one-argument overload passes its line on to this one, so only this one is hooked.
	@ModifyVariable(method = "addMessage(Lnet/minecraft/network/chat/Component;Lnet/minecraft/network/chat/MessageSignature;Lnet/minecraft/client/GuiMessageTag;)V", at = @At("HEAD"), argsOnly = true)
	*///?}
	private Component diorama$linkSharedWaypoint(Component contents) {
		return WaypointShare.withAddLink(contents);
	}
}
