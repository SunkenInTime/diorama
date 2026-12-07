package dev.diorama.bridge;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import dev.diorama.bridge.Wire.Kind;

/**
 * The bridge itself: namespaces, players' sessions, and the one thread that sends.
 *
 * <p>Sends happen on the bridge's own single thread, never the server's scheduler (which Folia
 * doesn't have). API calls store the new message and mark (player, namespace, kind) dirty; every
 * 100 ms that thread sends each dirty key's current message once, so a burst of calls costs one
 * send. What each player was last sent is kept on that thread alone, so an unchanged message isn't
 * sent again and a namespace's empty message goes only to players who had something from it.
 */
final class BridgeCore implements DioramaBridge, Listener, PluginMessageListener {
	static volatile BridgeCore instance;

	private static final long FLUSH_MS = 100;
	private static final long HELLO_RETRY_MS = 2000;
	private static final int HELLO_RETRIES = 3;
	private static final long RADAR_REQUEST_GAP_NANOS = TimeUnit.SECONDS.toNanos(2);
	private static final long SWEEP_SECONDS = 60;
	/** Marks a key to send again on a repeated hello, whatever it now holds; equals no real message. */
	private static final byte[] RESEND = new byte[0];

	private final Plugin plugin;
	private final Logger log;
	private final ScheduledThreadPoolExecutor thread;
	/** New each start: a client that heard another start's hello forgets what that one sent. */
	private final byte[] hello = Wire.hello(List.of(Wire.RADAR_REQUEST_FEATURE), java.util.concurrent.ThreadLocalRandom.current().nextLong());
	private final ConcurrentHashMap<String, NamespaceImpl> namespaces = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
	private final Set<Dirty> dirty = ConcurrentHashMap.newKeySet();
	/**
	 * Keys a plugin set again: sent even if the bytes match what was sent last, since the client
	 * may have timed the old ones out (a TTL), and a plugin setting them again means to restart it.
	 */
	private final Set<Dirty> forced = ConcurrentHashMap.newKeySet();

	private record Dirty(UUID player, String namespace, Kind kind) {
	}

	/** One connection of a player whose client registered diorama:share. */
	private static final class Session {
		final Player player;
		final long created = System.nanoTime();
		final AtomicLong lastRadarRequest = new AtomicLong();
		volatile DioramaClient client;
		volatile boolean radarRequested;
		// The rest only on the bridge's thread.
		/** Namespace name to the last message sent of each kind; null where it was empty or never sent. */
		final Map<String, byte[][]> sent = new HashMap<>();
		int helloRetries;
		ScheduledFuture<?> retry;

		Session(Player player) {
			this.player = player;
		}
	}

	BridgeCore(Plugin plugin) {
		this.plugin = plugin;
		this.log = plugin.getLogger();
		this.thread = new ScheduledThreadPoolExecutor(1, task -> {
			Thread t = new Thread(task, "Diorama Bridge");
			t.setDaemon(true);
			return t;
		});
		thread.setRemoveOnCancelPolicy(true);
		thread.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
		thread.scheduleWithFixedDelay(guard(this::flush), FLUSH_MS, FLUSH_MS, TimeUnit.MILLISECONDS);
		thread.scheduleWithFixedDelay(guard(this::sweep), SWEEP_SECONDS, SWEEP_SECONDS, TimeUnit.SECONDS);
	}

	void start() {
		for (Player player : Bukkit.getOnlinePlayers()) {
			if (player.getListeningPluginChannels().contains(Wire.CHANNEL)) {
				sayHello(player);
			}
		}
	}

	void stop() {
		thread.shutdownNow();
		try {
			thread.awaitTermination(1, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		for (NamespaceImpl namespace : namespaces.values()) {
			namespace.release();
		}
		namespaces.clear();
		sessions.clear();
		dirty.clear();
		forced.clear();
	}

	// API

	@Override
	public Namespace namespace(Plugin owner, String name) {
		Objects.requireNonNull(owner, "owner");
		Check.namespace(name);
		if (!owner.isEnabled()) {
			throw new IllegalStateException(owner.getName() + " isn't enabled, so it can't claim namespace \"" + name + "\"");
		}
		NamespaceImpl namespace = namespaces.computeIfAbsent(name, n -> new NamespaceImpl(this, owner, n));
		if (namespace.owner() != owner) {
			throw new IllegalArgumentException("namespace \"" + name + "\" belongs to " + namespace.owner().getName() + ", not " + owner.getName());
		}
		return namespace;
	}

	@Override
	public Optional<DioramaClient> client(Player player) {
		Session session = sessions.get(player.getUniqueId());
		return session == null ? Optional.empty() : Optional.ofNullable(session.client);
	}

	/** {@code force}: a plugin set it, so it's sent again to those it reaches even if unchanged. */
	void changedForEveryone(String namespace, Kind kind, boolean force) {
		NamespaceImpl owner = namespaces.get(namespace);
		for (Map.Entry<UUID, Session> entry : sessions.entrySet()) {
			if (entry.getValue().client != null) {
				Dirty key = new Dirty(entry.getKey(), namespace, kind);
				// A player with their own state of the kind doesn't see everyone's: theirs isn't sent again.
				if (force && (owner == null || !owner.hasOwn(entry.getKey(), kind))) {
					forced.add(key);
				}
				dirty.add(key);
			}
		}
	}

	/** {@code force}: a plugin set it, so it's sent again even if unchanged. */
	void changedFor(UUID player, String namespace, Kind kind, boolean force) {
		Session session = sessions.get(player);
		// A client that hasn't answered yet gets everything once it does.
		if (session != null && session.client != null) {
			Dirty key = new Dirty(player, namespace, kind);
			if (force) {
				forced.add(key);
			}
			dirty.add(key);
		}
	}

	// Server events

	@EventHandler(priority = EventPriority.MONITOR)
	public void onRegisterChannel(PlayerRegisterChannelEvent event) {
		if (Wire.CHANNEL.equals(event.getChannel())) {
			sayHello(event.getPlayer());
		}
	}

	/**
	 * From 1.20.2 a client registers its channels while it's still configuring, when the server can
	 * drop what's sent to it, so the bridge says hello again once the player is in.
	 */
	@EventHandler(priority = EventPriority.MONITOR)
	public void onJoin(PlayerJoinEvent event) {
		Player player = event.getPlayer();
		if (player.getListeningPluginChannels().contains(Wire.CHANNEL)) {
			sayHello(player);
		}
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onQuit(PlayerQuitEvent event) {
		Player player = event.getPlayer();
		UUID uuid = player.getUniqueId();
		Session session = sessions.get(uuid);
		if (session != null && session.player != player) {
			return; // a newer connection of the same player
		}
		if (session != null && sessions.remove(uuid, session)) {
			onThread(() -> cancelRetry(session));
		}
		for (NamespaceImpl namespace : namespaces.values()) {
			namespace.forget(uuid);
		}
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onPluginDisable(PluginDisableEvent event) {
		Plugin disabled = event.getPlugin();
		if (disabled == plugin) {
			return;
		}
		for (Iterator<NamespaceImpl> it = namespaces.values().iterator(); it.hasNext();) {
			NamespaceImpl namespace = it.next();
			if (namespace.owner() == disabled) {
				it.remove();
				namespace.release();
				// With the namespace gone, a flush sends its empty messages to whoever had something.
				for (Kind kind : Kind.ALL) {
					changedForEveryone(namespace.name(), kind, false);
				}
			}
		}
	}

	@Override
	public void onPluginMessageReceived(String channel, Player player, byte[] message) {
		if (!Wire.CHANNEL.equals(channel) || message.length == 0) {
			return;
		}
		int kind = message[0] & 0xFF;
		if (kind == Wire.HELLO) {
			DioramaClient client = Wire.readHello(message);
			if (client != null) {
				answered(player, client);
			}
		} else if (kind == Wire.RADAR_REQUEST) {
			String target = Wire.readRadarRequest(message);
			Session session = sessions.get(player.getUniqueId());
			if (target == null || session == null || !session.radarRequested) {
				return;
			}
			long now = System.nanoTime();
			long last = session.lastRadarRequest.get();
			if (last != 0 && now - last < RADAR_REQUEST_GAP_NANOS || !session.lastRadarRequest.compareAndSet(last, now)) {
				return;
			}
			Bukkit.getPluginManager().callEvent(new DioramaRadarRequestEvent(player, target, !Bukkit.isPrimaryThread()));
		}
	}

	// Handshake

	private Session session(Player player) {
		return sessions.compute(player.getUniqueId(), (uuid, old) -> old != null && old.player == player ? old : new Session(player));
	}

	/** Sends the hello now, and again every 2 s, up to 3 times, until the client answers. */
	private void sayHello(Player player) {
		Session session = session(player);
		onThread(() -> {
			if (sessions.get(player.getUniqueId()) != session) {
				return;
			}
			cancelRetry(session);
			session.helloRetries = 0;
			send(session, hello);
			if (session.client == null) {
				scheduleRetry(session);
			}
		});
	}

	private void scheduleRetry(Session session) {
		try {
			session.retry = thread.schedule(guard(() -> {
				session.retry = null;
				if (sessions.get(session.player.getUniqueId()) != session || session.client != null || session.helloRetries >= HELLO_RETRIES
					|| !session.player.getListeningPluginChannels().contains(Wire.CHANNEL)) {
					return;
				}
				session.helloRetries++;
				send(session, hello);
				scheduleRetry(session);
			}), HELLO_RETRY_MS, TimeUnit.MILLISECONDS);
		} catch (RejectedExecutionException e) {
			// Shutting down.
		}
	}

	private static void cancelRetry(Session session) {
		if (session.retry != null) {
			session.retry.cancel(false);
			session.retry = null;
		}
	}

	/**
	 * The client answered a hello. The first answer fires the ready event; every answer sends the
	 * player everything again, since a client answers a hello after forgetting what it had.
	 */
	private void answered(Player player, DioramaClient client) {
		Session session = session(player);
		boolean first = session.client == null;
		session.radarRequested = client.supports(Wire.RADAR_REQUEST_FEATURE);
		session.client = client;
		if (first) {
			Bukkit.getPluginManager().callEvent(new DioramaClientReadyEvent(player, client, !Bukkit.isPrimaryThread()));
		}
		onThread(() -> {
			if (sessions.get(player.getUniqueId()) != session) {
				return;
			}
			cancelRetry(session);
			UUID uuid = player.getUniqueId();
			for (Map.Entry<String, byte[][]> entry : session.sent.entrySet()) {
				byte[][] sent = entry.getValue();
				for (Kind kind : Kind.ALL) {
					if (sent[kind.ordinal()] != null) {
						sent[kind.ordinal()] = RESEND;
						dirty.add(new Dirty(uuid, entry.getKey(), kind));
					}
				}
			}
			for (NamespaceImpl namespace : namespaces.values()) {
				for (Kind kind : Kind.ALL) {
					if (namespace.effective(uuid, kind) != null) {
						dirty.add(new Dirty(uuid, namespace.name(), kind));
					}
				}
			}
		});
	}

	// The bridge's thread

	private void flush() {
		for (Iterator<Dirty> it = dirty.iterator(); it.hasNext();) {
			Dirty key = it.next();
			it.remove();
			boolean force = forced.remove(key);
			Session session = sessions.get(key.player());
			if (session == null || session.client == null) {
				continue;
			}
			NamespaceImpl namespace = namespaces.get(key.namespace());
			byte[] message = namespace == null ? null : namespace.effective(key.player(), key.kind());
			byte[] empty = Wire.empty(key.kind(), key.namespace());
			if (message != null && Arrays.equals(message, empty)) {
				message = null;
			}
			byte[][] sent = session.sent.get(key.namespace());
			byte[] last = sent == null ? null : sent[key.kind().ordinal()];
			if (!force && last != RESEND && (last == null ? message == null : Arrays.equals(last, message))) {
				continue;
			}
			send(session, message == null ? empty : message);
			if (message != null) {
				if (sent == null) {
					sent = new byte[Kind.ALL.length][];
					session.sent.put(key.namespace(), sent);
				}
				sent[key.kind().ordinal()] = message;
			} else if (sent != null) {
				sent[key.kind().ordinal()] = null;
				if (Arrays.stream(sent).allMatch(m -> m == null)) {
					session.sent.remove(key.namespace());
				}
			}
		}
	}

	/** Drops sessions of connections that never joined, such as a login cut off while configuring. */
	private void sweep() {
		long now = System.nanoTime();
		for (Iterator<Session> it = sessions.values().iterator(); it.hasNext();) {
			Session session = it.next();
			if (now - session.created > TimeUnit.SECONDS.toNanos(SWEEP_SECONDS) && !session.player.isOnline()) {
				it.remove();
				cancelRetry(session);
			}
		}
	}

	private void send(Session session, byte[] message) {
		try {
			// Queues a packet on the player's connection; safe from any thread. Bukkit drops it if the
			// client hasn't registered the channel, or has no connection yet.
			session.player.sendPluginMessage(plugin, Wire.CHANNEL, message);
		} catch (RuntimeException e) {
			if (plugin.isEnabled()) {
				log.log(Level.WARNING, "Couldn't send a Diorama message to " + session.player.getName(), e);
			}
		}
	}

	private void onThread(Runnable task) {
		try {
			thread.execute(guard(task));
		} catch (RejectedExecutionException e) {
			// Shutting down.
		}
	}

	/** A scheduled task that throws is never run again, so nothing may escape. */
	private Runnable guard(Runnable task) {
		return () -> {
			try {
				task.run();
			} catch (Throwable t) {
				log.log(Level.SEVERE, "Diorama Bridge task failed", t);
			}
		};
	}
}
