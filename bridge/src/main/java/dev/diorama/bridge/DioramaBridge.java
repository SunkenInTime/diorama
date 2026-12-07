package dev.diorama.bridge;

import java.util.Optional;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Diorama Bridge's API: what a plugin uses to show things on the maps of players who have Diorama.
 * Get it with {@link #get()}, or from Bukkit's {@code ServicesManager}. Every method can be called
 * from any thread, on Spigot, Paper and Folia.
 *
 * <p>Not for implementing: the bridge plugin provides the only implementation.
 */
public interface DioramaBridge {
	/**
	 * The bridge's API. Your plugin must {@code depend} or {@code softdepend} on {@code DioramaBridge}
	 * in its {@code plugin.yml}, so the bridge is enabled first.
	 *
	 * @return the API
	 * @throws IllegalStateException when the bridge plugin isn't enabled
	 */
	static DioramaBridge get() {
		DioramaBridge bridge = BridgeCore.instance;
		if (bridge == null) {
			throw new IllegalStateException("Diorama Bridge isn't enabled: put diorama-bridge.jar in plugins and add depend: [DioramaBridge] to your plugin.yml");
		}
		return bridge;
	}

	/**
	 * Claims a namespace for a plugin, or gives back the one it claimed. A namespace's overlays,
	 * markers, filters and radar rule are separate from every other namespace's. When the plugin is
	 * disabled, everything its namespaces showed is taken away and their names are free again.
	 *
	 * @param owner the enabled plugin that owns it
	 * @param name 1 to 32 characters of {@code a-z 0-9 _ . -}
	 * @return the namespace; the same one each time the same plugin asks
	 * @throws IllegalArgumentException when the name is malformed, or another plugin owns it
	 * @throws IllegalStateException when the owner isn't enabled
	 */
	Namespace namespace(Plugin owner, String name);

	/**
	 * A player's Diorama, once it has answered the bridge's hello.
	 *
	 * @param player an online player
	 * @return their Diorama, or empty when they have none, an older one, or it hasn't answered yet
	 */
	Optional<DioramaClient> client(Player player);
}
