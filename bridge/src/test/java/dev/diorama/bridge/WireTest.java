package dev.diorama.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * The exact bytes of each message, written out by hand from docs/server-api.md. The client parses
 * these; nothing else in the build would notice if the encoder drifted from the documented layout.
 */
class WireTest {
	/** Bytes from ints, so the expected arrays can be written without casts. */
	private static byte[] bytes(int... values) {
		byte[] out = new byte[values.length];
		for (int i = 0; i < values.length; i++) {
			out[i] = (byte) values[i];
		}
		return out;
	}

	@Test
	void hello() {
		assertArrayEquals(bytes(
			9, 0, 0,                 // kind, empty utf
			0, 1,                    // version 1
			0, 1,                    // one feature
			0, 13, 'r', 'a', 'd', 'a', 'r', '_', 'r', 'e', 'q', 'u', 'e', 's', 't',
			0x01, 0x23, 0x45, 0x67, 0x89, 0xAB, 0xCD, 0xEF   // this start of the bridge
		), Wire.hello(List.of("radar_request"), 0x0123456789ABCDEFL));
	}

	@Test
	void rectangleOverlay() {
		Overlay overlay = Overlay.rectangle("a", "m:o", -1, 2, 3, 4)
			.fill(0x3300FF00).outline(0xCC00FF00).priority(5).ttl(60).label("L").build();
		assertArrayEquals(bytes(
			10, 0, 0,                // kind, empty utf
			0, 2, 'n', 's',          // namespace
			0, 1,                    // one overlay
			0, 44,                   // entry length
			0, 1, 'a',               // id
			0, 3, 'm', ':', 'o',     // dimension
			0,                       // rectangle
			0xFF, 0xFF, 0xFF, 0xFF,  // x1 -1
			0, 0, 0, 2,              // z1
			0, 0, 0, 3,              // x2
			0, 0, 0, 4,              // z2
			0x33, 0x00, 0xFF, 0x00,  // fill
			0xCC, 0x00, 0xFF, 0x00,  // outline
			0, 0, 0, 5,              // priority
			0, 0, 0, 60,             // ttl
			0, 1, 'L'                // label
		), Wire.overlays("ns", List.of(overlay)));
	}

	@Test
	void polygonOverlay() {
		Overlay overlay = Overlay.polygon("p", "m:o", List.of(new Overlay.Point(0, 0), new Overlay.Point(10, 0), new Overlay.Point(0, 256)))
			.build();
		assertArrayEquals(bytes(
			10, 0, 0,
			0, 2, 'n', 's',
			0, 1,
			0, 53,                   // entry length
			0, 1, 'p',
			0, 3, 'm', ':', 'o',
			1,                       // polygon
			0, 3,                    // three corners
			0, 0, 0, 0, 0, 0, 0, 0,
			0, 0, 0, 10, 0, 0, 0, 0,
			0, 0, 0, 0, 0, 0, 1, 0,
			0, 0, 0, 0,              // no fill
			0, 0, 0, 0,              // no outline
			0, 0, 0, 0,              // priority
			0, 0, 0, 0,              // ttl
			0, 0                     // no label
		), Wire.overlays("ns", List.of(overlay)));
	}

	@Test
	void markers() {
		Marker marker = Marker.at("m", "m:o", 1, -64, 2).icon("d:x").color(0xFFFF3030).text("Hi").ttl(java.time.Duration.ofMillis(1500)).build();
		assertArrayEquals(bytes(
			12, 0, 0,
			0, 2, 'n', 's',
			0, 1,
			0, 37,                   // entry length
			0, 1, 'm',
			0, 3, 'm', ':', 'o',
			0, 0, 0, 1,              // x
			0xFF, 0xFF, 0xFF, 0xC0,  // y -64
			0, 0, 0, 2,              // z
			0, 0xFF, 0x30, 0x30,     // colour, RGB only
			0, 3, 'd', ':', 'x',     // icon
			0, 2, 'H', 'i',          // text
			0, 0, 0, 2               // ttl, 1.5 s rounded up
		), Wire.markers("ns", List.of(marker)));
	}

	@Test
	void filters() {
		Filters filters = Filters.builder().hideBlocks("a:b").hideEntities("c:d", "#e:f").hidePortals(true).build();
		assertArrayEquals(bytes(
			11, 0, 0,
			0, 2, 'n', 's',
			0, 1, 0, 3, 'a', ':', 'b',
			0, 2, 0, 3, 'c', ':', 'd', 0, 4, '#', 'e', ':', 'f',
			0, 1, 0, 12, 'h', 'i', 'd', 'e', '_', 'p', 'o', 'r', 't', 'a', 'l', 's'
		), Wire.filters("ns", filters));
		assertArrayEquals(bytes(11, 0, 0, 0, 2, 'n', 's', 0, 0, 0, 0, 0, 0), Wire.filters("ns", Filters.none()));
	}

	@Test
	void radar() {
		UUID uuid = new UUID(0x0102030405060708L, 0x090A0B0C0D0E0F10L);
		assertArrayEquals(bytes(
			13, 0, 0,
			0, 2, 'n', 's',
			2,                       // only these players
			0, 1,
			1, 2, 3, 4, 5, 6, 7, 8,
			9, 10, 11, 12, 13, 14, 15, 16
		), Wire.radar("ns", RadarRule.onlyPlayers(List.of(uuid, uuid))));
		assertArrayEquals(bytes(13, 0, 0, 0, 2, 'n', 's', 1, 0, 0), Wire.radar("ns", RadarRule.hideAllPlayers()));
		assertArrayEquals(bytes(13, 0, 0, 0, 2, 'n', 's', 0, 0, 0), Wire.radar("ns", RadarRule.showAll()));
	}

	@Test
	void readsClientHelloAndRadarRequest() {
		DioramaClient client = Wire.readHello(bytes(
			9, 0, 0, 0, 1, 0, 6, '0', '.', '1', '4', '.', '0',
			0, 2, 0, 5, 'r', 'a', 'd', 'a', 'r', 0, 13, 'r', 'a', 'd', 'a', 'r', '_', 'r', 'e', 'q', 'u', 'e', 's', 't'));
		assertEquals(1, client.protocolVersion());
		assertEquals("0.14.0", client.dioramaVersion());
		assertTrue(client.supports("radar") && client.supports("radar_request"));
		assertNull(Wire.readHello(bytes(9, 0, 0, 0, 1)));
		assertEquals("Bob", Wire.readRadarRequest(bytes(14, 0, 0, 0, 3, 'B', 'o', 'b')));
		assertEquals("", Wire.readRadarRequest(bytes(14, 0, 0, 0, 0)));
	}

	@Test
	void tooBigThrows() {
		List<Overlay> overlays = new ArrayList<>();
		List<Overlay.Point> corners = new ArrayList<>();
		for (int i = 0; i < Overlay.MAX_CORNERS; i++) {
			corners.add(new Overlay.Point(i, i * i));
		}
		for (int i = 0; i < 20; i++) {
			overlays.add(Overlay.polygon("p" + i, "minecraft:overworld", corners).build());
		}
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Wire.overlays("ns", overlays));
		assertTrue(e.getMessage().contains("32766"), e.getMessage());
	}

	@Test
	void checksArguments() {
		assertThrows(IllegalArgumentException.class, () -> Check.namespace("Bad"));
		assertThrows(IllegalArgumentException.class, () -> Check.namespace("a".repeat(33)));
		assertThrows(IllegalArgumentException.class, () -> Overlay.rectangle("", "m:o", 0, 0, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> Overlay.rectangle("x".repeat(65), "m:o", 0, 0, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> Overlay.polygon("p", "m:o", List.of(new Overlay.Point(0, 0), new Overlay.Point(1, 1))));
		assertThrows(IllegalArgumentException.class, () -> Overlay.rectangle("r", "m:o", 0, 0, 1, 1).label("x".repeat(65)));
		assertThrows(IllegalArgumentException.class, () -> Overlay.rectangle("r", "m:o", 0, 0, 1, 1).ttl(86_401));
		assertThrows(IllegalArgumentException.class, () -> Marker.at("m", "m:o", 0, 0, 0).text("x".repeat(33)));
		List<UUID> many = new ArrayList<>();
		for (int i = 0; i < 1025; i++) {
			many.add(new UUID(0, i));
		}
		assertThrows(IllegalArgumentException.class, () -> RadarRule.onlyPlayers(many));
		List<Marker> markers = new ArrayList<>();
		for (int i = 0; i < 257; i++) {
			markers.add(Marker.at("m" + i, "m:o", 0, 0, 0).build());
		}
		assertThrows(IllegalArgumentException.class, () -> Wire.markers("ns", markers));
	}
}
