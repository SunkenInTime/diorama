package dev.diorama;

import dev.diorama.waypoint.Waypoint;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.CommonComponents;
import org.jspecify.annotations.Nullable;

/**
 * The waypoints the map's Go to box offers for a name typed into it (#511), in a list just above the
 * box, as the chat box lists a command's completions above itself. Up and Down or the mouse pick
 * one, Tab writes its name into the box, and Enter or a click takes the view to it. Only the
 * waypoints with a pin on the map shown are offered: one in another dimension has no spot here.
 * Xaero's World Map has no such search; JourneyMap's waypoint manager has a filter, but no way to
 * jump the map from it.
 */
final class GoSuggestions {
	/** More would cover the map; typing more letters narrows them down. */
	private static final int MAX = 6;
	private static final int ROW = 12;
	private static final int PAD = 3;
	private static final int SWATCH = 7;
	private static final int MAX_WIDTH = 260;
	private static final int TEXT = 0xFFFFFFFF;
	/** A hidden waypoint's name, and every row's coordinates. */
	private static final int INFO = 0xFF9BA3AE;

	private final Font font;
	private List<Waypoint> shown = List.of();
	/** How many of them there's room to list. */
	private int rows;
	private int selected;
	private int x;
	private int bottom;
	private int width;
	/** Where the mouse was last frame: only a mouse that moves picks the row it's over, so it doesn't fight Up and Down. */
	private int mouseX = Integer.MIN_VALUE;
	private int mouseY = Integer.MIN_VALUE;

	GoSuggestions(Font font) {
		this.font = font;
	}

	/**
	 * The waypoints among {@code candidates} whose name has {@code typed} in it, any case, the best
	 * matches first: the whole name, then names starting with it, then a word in the name starting
	 * with it, then anywhere. Hidden ones go after shown ones of the same kind, as in the list.
	 */
	static List<Waypoint> matches(String typed, List<Waypoint> candidates, int max) {
		String query = typed.trim().toLowerCase(Locale.ROOT);
		if (query.isEmpty()) {
			return List.of();
		}
		record Match(Waypoint waypoint, String name, int rank) {
		}
		List<Match> found = new ArrayList<>();
		for (Waypoint waypoint : candidates) {
			String name = waypoint.shownName().toLowerCase(Locale.ROOT);
			int rank = rank(name, query);
			if (rank >= 0) {
				found.add(new Match(waypoint, name, rank));
			}
		}
		found.sort(Comparator.comparingInt(Match::rank).thenComparing(m -> !m.waypoint().visible).thenComparing(Match::name));
		return found.stream().limit(max).map(Match::waypoint).toList();
	}

	/** 0 for the whole name, 1 for its start, 2 for a word's start, 3 for anywhere else, -1 for not in it. */
	private static int rank(String name, String query) {
		int at = name.indexOf(query);
		if (at < 0) {
			return -1;
		}
		if (name.equals(query)) {
			return 0;
		}
		if (at == 0) {
			return 1;
		}
		for (; at > 0; at = name.indexOf(query, at + 1)) {
			if (!Character.isLetterOrDigit(name.charAt(at - 1))) {
				return 2;
			}
		}
		return 3;
	}

	/** Lists the waypoints {@code typed} finds, keeping the one picked if it's still there. */
	void update(String typed, List<Waypoint> candidates) {
		Waypoint picked = this.selected();
		this.shown = matches(typed, candidates, MAX);
		this.rows = this.shown.size();
		int index = picked == null ? -1 : this.shown.indexOf(picked);
		this.selected = Math.max(0, index);
	}

	void clear() {
		this.shown = List.of();
		this.rows = 0;
		this.selected = 0;
	}

	boolean isEmpty() {
		return this.rows == 0;
	}

	/** The waypoint Enter goes to: the one picked, the best match until then. */
	@Nullable Waypoint selected() {
		return this.rows == 0 ? null : this.shown.get(this.selected);
	}

	/** Up or Down: the next row that way, round from the last to the first. */
	void move(int step) {
		if (this.rows > 0) {
			this.selected = Math.floorMod(this.selected + step, this.rows);
		}
	}

	/**
	 * Lays the list out just above a box at {@code boxX}, {@code boxY}: at least as wide as it, wider
	 * for long names, and only as many rows as there's room for under {@code top}.
	 */
	void place(int boxX, int boxY, int boxWidth, int top, int screenWidth) {
		this.x = boxX;
		this.bottom = boxY - 1;
		this.rows = Math.min(this.shown.size(), Math.max(0, (this.bottom - 2 - top) / ROW));
		this.selected = Math.min(this.selected, Math.max(0, this.rows - 1));
		int widest = boxWidth;
		for (Waypoint waypoint : this.shown.subList(0, this.rows)) {
			widest = Math.max(widest, this.rowWidth(waypoint));
		}
		this.width = Math.min(widest, Math.min(MAX_WIDTH, screenWidth - boxX - 4));
	}

	private int rowWidth(Waypoint waypoint) {
		return PAD + SWATCH + 4 + this.font.width(waypoint.shownName()) + 10 + this.font.width(where(waypoint)) + PAD;
	}

	private static String where(Waypoint waypoint) {
		return waypoint.x + ", " + waypoint.y + ", " + waypoint.z;
	}

	private int top() {
		return this.bottom - this.rows * ROW - 2;
	}

	/** The row under a point, or -1. */
	int at(double x, double y) {
		if (this.rows == 0 || x < this.x || x >= this.x + this.width || y < this.top() || y >= this.bottom) {
			return -1;
		}
		return Math.min(this.rows - 1, Math.max(0, (int) Math.floor((y - this.top() - 1) / ROW)));
	}

	@Nullable Waypoint waypointAt(double x, double y) {
		int row = this.at(x, y);
		return row < 0 ? null : this.shown.get(row);
	}

	void draw(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
		if (this.rows == 0) {
			return;
		}
		if (mouseX != this.mouseX || mouseY != this.mouseY) {
			int row = this.at(mouseX, mouseY);
			if (row >= 0 && this.mouseX != Integer.MIN_VALUE) {
				this.selected = row;
			}
			this.mouseX = mouseX;
			this.mouseY = mouseY;
		}
		int top = this.top();
		// The right-click menu's frame and highlight, so the two read as the map's own.
		graphics.fill(this.x - 1, top - 1, this.x + this.width + 1, this.bottom + 1, 0xFF3A4048);
		graphics.fill(this.x, top, this.x + this.width, this.bottom, 0xF0101418);
		for (int i = 0; i < this.rows; i++) {
			Waypoint waypoint = this.shown.get(i);
			int rowTop = top + 1 + i * ROW;
			if (i == this.selected) {
				graphics.fill(this.x + 1, rowTop, this.x + this.width - 1, rowTop + ROW, 0xFF2D3A4E);
			}
			// The pin's colour, as a dot of it beside the name; a copy from another dimension comes faded.
			int sx = this.x + PAD;
			int sy = rowTop + (ROW - SWATCH) / 2;
			graphics.fill(sx, sy, sx + SWATCH, sy + SWATCH, 0xFF000000);
			graphics.fill(sx + 1, sy + 1, sx + SWATCH - 1, sy + SWATCH - 1, waypoint.color >>> 24 == 0 ? 0xFF000000 | waypoint.color : waypoint.color);
			String coordinates = where(waypoint);
			int coordinatesX = this.x + this.width - PAD - this.font.width(coordinates);
			int nameX = sx + SWATCH + 4;
			String name = waypoint.shownName();
			int room = coordinatesX - 10 - nameX;
			if (this.font.width(name) > room) {
				String ellipsis = CommonComponents.ELLIPSIS.getString();
				name = this.font.plainSubstrByWidth(name, Math.max(0, room - this.font.width(ellipsis))) + ellipsis;
			}
			graphics.text(this.font, name, nameX, rowTop + 2, waypoint.visible ? TEXT : INFO, false);
			graphics.text(this.font, coordinates, coordinatesX, rowTop + 2, INFO, false);
		}
	}

	/** For tests: the names listed, top first. */
	List<String> names() {
		return this.shown.stream().limit(this.rows).map(Waypoint::shownName).toList();
	}

	/** For tests: the middle of a row, in GUI coordinates. */
	float[] centreOf(int row) {
		return new float[] {this.x + this.width / 2.0F, this.top() + 1 + row * ROW + ROW / 2.0F};
	}
}
