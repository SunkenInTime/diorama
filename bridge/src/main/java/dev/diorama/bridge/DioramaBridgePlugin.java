package dev.diorama.bridge;

import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * The bridge plugin's main class, which Bukkit loads. Plugins use {@link DioramaBridge#get()}
 * rather than this.
 */
public final class DioramaBridgePlugin extends JavaPlugin {
	private BridgeCore core;

	/** Called by Bukkit. */
	public DioramaBridgePlugin() {
	}

	@Override
	public void onEnable() {
		core = new BridgeCore(this);
		getServer().getMessenger().registerOutgoingPluginChannel(this, Wire.CHANNEL);
		getServer().getMessenger().registerIncomingPluginChannel(this, Wire.CHANNEL, core);
		getServer().getPluginManager().registerEvents(core, this);
		getServer().getServicesManager().register(DioramaBridge.class, core, this, ServicePriority.Normal);
		BridgeCore.instance = core;
		core.start();
	}

	@Override
	public void onDisable() {
		BridgeCore.instance = null;
		if (core != null) {
			getServer().getServicesManager().unregister(DioramaBridge.class, core);
			core.stop();
			core = null;
		}
	}
}
