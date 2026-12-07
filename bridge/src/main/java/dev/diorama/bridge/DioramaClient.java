package dev.diorama.bridge;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A player's Diorama, as its answer to the bridge's hello describes it. Immutable.
 *
 * @see DioramaBridge#client(org.bukkit.entity.Player)
 */
public final class DioramaClient {
	/** Feature of a client that paints overlays. */
	public static final String OVERLAYS = "overlays";
	/** Feature of a client that takes filters. */
	public static final String FILTERS = "filters";
	/** Feature of a client that shows server markers. */
	public static final String MARKERS = "markers";
	/** Feature of a client that follows radar rules. */
	public static final String RADAR = "radar";
	/** Feature of a client that can ask the server to see players on its radar. */
	public static final String RADAR_REQUEST = "radar_request";

	private final int protocolVersion;
	private final String dioramaVersion;
	private final Set<String> features;

	DioramaClient(int protocolVersion, String dioramaVersion, List<String> features) {
		this.protocolVersion = protocolVersion;
		this.dioramaVersion = dioramaVersion;
		this.features = Set.copyOf(new LinkedHashSet<>(features));
	}

	/** {@return the protocol version the client speaks; 1 for Diorama 0.14.0} */
	public int protocolVersion() {
		return protocolVersion;
	}

	/** {@return Diorama's own version, such as {@code 0.14.0}} */
	public String dioramaVersion() {
		return dioramaVersion;
	}

	/** {@return the features the client listed, such as {@code overlays} and {@code radar_request}} */
	public Set<String> features() {
		return features;
	}

	/**
	 * Says whether the client listed a feature.
	 *
	 * @param feature a feature name, such as {@link #OVERLAYS}
	 * @return whether it has it
	 */
	public boolean supports(String feature) {
		return features.contains(feature);
	}

	@Override
	public String toString() {
		return "Diorama " + dioramaVersion + " (protocol " + protocolVersion + ", " + String.join(", ", features.stream().sorted().toList()) + ")";
	}
}
