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
	/** Rows shown at once; more scroll, with Up and Down or the wheel. */
	private static final int ROWS = 6;
	/** Past this many, typing more letters is quicker than scrolling. */
	private static final int MOST = 100;
	private static final int ROW = 12;
	private static final int PAD = 3;
	private static final int SWATCH = 7;
	private static final int SCROLLBAR = 2;
	private static final int MAX_WIDTH = 260;
	private static final int TEXT = 0xFFFFFFFF;
	/** A hidden waypoint's name, and every row's coordinates. */
	private static final int INFO = 0xFF9BA3AE;

	private final Font font;
	/** Every match, best first; {@link #rows} of them from {@link #first} are listed. */
	private List<Waypoint> found = List.of();
	/** What they were found for, lower case: the pick stays while it's the same. */
	private String query = "";
	private int selected;
	private int first;
	private int rows;
	/** How many rows there's room for above the box, as last laid out. */
	private int room = ROWS;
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

	/**
	 * Lists the waypoints {@code typed} finds. Asked again every frame, so a waypoint moved or
	 * removed meanwhile (a server's, say) is listed as it is now. Other text picks the best match,
	 * or {@code wanted} if it's among them (the one Tab wrote the name of), scrolled into sight. The
	 * same text keeps the pick and the scroll: the same waypoint, or for one made anew since (a
	 * server's), the one with its ID.
	 */
	void update(String typed, List<Waypoint> candidates, @Nullable Waypoint wanted) {
		String query = typed.trim().toLowerCase(Locale.ROOT);
		boolean same = query.equals(this.query);
		Waypoint picked = same ? this.selected() : wanted;
		this.found = matches(query, candidates, MOST);
		this.query = query;
		// At once, not at the next layout: a click can come before it.
		this.rows = Math.min(this.room, this.found.size());
		this.selected = Math.max(0, this.indexOf(picked));
		if (same) {
			this.keepInRange();
		} else {
			this.show(this.selected);
		}
	}

	/** Where {@code waypoint} is among the matches, or the first with its ID; -1 for neither. */
	private int indexOf(@Nullable Waypoint waypoint) {
		if (waypoint == null) {
			return -1;
		}
		int sameId = -1;
		for (int i = 0; i < this.found.size(); i++) {
			Waypoint match = this.found.get(i);
			if (match == waypoint) {
				return i;
			}
			if (sameId < 0 && match.id.equals(waypoint.id)) {
				sameId = i;
			}
		}
		return sameId;
	}

	void clear() {
		this.found = List.of();
		this.query = "";
		this.rows = 0;
		this.selected = 0;
		this.first = 0;
	}

	boolean isEmpty() {
		return this.found.isEmpty() || this.rows == 0;
	}

	/** The waypoint Enter goes to: the one picked, the best match until then. */
	@Nullable Waypoint selected() {
		return this.found.isEmpty() ? null : this.found.get(this.selected);
	}

	/** Up or Down: the next match that way, round from the last to the first, scrolled into sight. */
	void move(int step) {
		if (!this.found.isEmpty()) {
			this.selected = Math.floorMod(this.selected + step, this.found.size());
			this.show(this.selected);
		}
	}

	/** The wheel over the list: {@code rows} rows on, without changing the pick. */
	void scroll(int rows) {
		this.first = Math.max(0, Math.min(this.found.size() - this.rows, this.first + rows));
	}

	private void show(int index) {
		if (index < this.first) {
			this.first = index;
		} else if (this.rows > 0 && index >= this.first + this.rows) {
			this.first = index - this.rows + 1;
		}
		this.keepInRange();
	}

	private void keepInRange() {
		this.first = Math.max(0, Math.min(this.first, this.found.size() - Math.max(1, this.rows)));
	}

	/**
	 * Lays the list out just above a box at {@code boxX}, {@code boxY}: at least as wide as it, wider
	 * for long names but not past {@code right}, where the map's other buttons are, and only as many
	 * rows as there's room for below {@code top}.
	 */
	void place(int boxX, int boxY, int boxWidth, int top, int right) {
		this.x = boxX;
		this.bottom = boxY - 1;
		this.room = Math.min(ROWS, Math.max(0, (this.bottom - 2 - top) / ROW));
		this.rows = Math.min(this.room, this.found.size());
		// Where the wheel left it, so the pick isn't scrolled back into sight every frame.
		this.keepInRange();
		int widest = boxWidth;
		for (Waypoint waypoint : this.found.subList(this.first, this.first + this.rows)) {
			widest = Math.max(widest, this.rowWidth(waypoint));
		}
		this.width = Math.max(boxWidth, Math.min(widest, Math.min(MAX_WIDTH, right - boxX)));
	}

	private int rowWidth(Waypoint waypoint) {
		int scrollbar = this.found.size() > this.rows ? SCROLLBAR + 2 : 0;
		return PAD + SWATCH + 4 + this.font.width(waypoint.shownName()) + 10 + this.font.width(where(waypoint)) + PAD + scrollbar;
	}

	private static String where(Waypoint waypoint) {
		return waypoint.x + ", " + waypoint.y + ", " + waypoint.z;
	}

	private int top() {
		return this.bottom - this.rows * ROW - 2;
	}

	/** Whether a point is on the list. */
	boolean contains(double x, double y) {
		return !this.isEmpty() && x >= this.x - 1 && x < this.x + this.width + 1 && y >= this.top() - 1 && y < this.bottom + 1;
	}

	/** The match listed under a point, or null. */
	@Nullable Waypoint waypointAt(double x, double y) {
		int row = this.rowAt(x, y);
		return row < 0 ? null : this.found.get(this.first + row);
	}

	private int rowAt(double x, double y) {
		if (!this.contains(x, y)) {
			return -1;
		}
		return Math.min(this.rows - 1, Math.max(0, (int) Math.floor((y - this.top() - 1) / ROW)));
	}

	void draw(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
		if (this.isEmpty()) {
			return;
		}
		if (mouseX != this.mouseX || mouseY != this.mouseY) {
			int row = this.rowAt(mouseX, mouseY);
			if (row >= 0 && this.mouseX != Integer.MIN_VALUE) {
				this.selected = this.first + row;
			}
			this.mouseX = mouseX;
			this.mouseY = mouseY;
		}
		int top = this.top();
		boolean more = this.found.size() > this.rows;
		int inner = this.x + this.width - (more ? SCROLLBAR + 2 : 0);
		// The right-click menu's frame and highlight, so the two read as the map's own.
		graphics.fill(this.x - 1, top - 1, this.x + this.width + 1, this.bottom + 1, 0xFF3A4048);
		graphics.fill(this.x, top, this.x + this.width, this.bottom, 0xF0101418);
		for (int i = 0; i < this.rows; i++) {
			Waypoint waypoint = this.found.get(this.first + i);
			int rowTop = top + 1 + i * ROW;
			if (this.first + i == this.selected) {
				graphics.fill(this.x + 1, rowTop, inner - 1, rowTop + ROW, 0xFF2D3A4E);
			}
			// The pin's colour, as a dot of it beside the name; a copy from another dimension comes faded.
			int sx = this.x + PAD;
			int sy = rowTop + (ROW - SWATCH) / 2;
			graphics.fill(sx, sy, sx + SWATCH, sy + SWATCH, 0xFF000000);
			graphics.fill(sx + 1, sy + 1, sx + SWATCH - 1, sy + SWATCH - 1, waypoint.color >>> 24 == 0 ? 0xFF000000 | waypoint.color : waypoint.color);
			String coordinates = where(waypoint);
			int coordinatesX = inner - PAD - this.font.width(coordinates);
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
		if (more) {
			// How far down the matches the rows shown are.
			int track = this.bottom - top - 2;
			int thumb = Math.max(4, track * this.rows / this.found.size());
			int thumbTop = top + 1 + (track - thumb) * this.first / Math.max(1, this.found.size() - this.rows);
			int sx = this.x + this.width - SCROLLBAR - 1;
			graphics.fill(sx, thumbTop, sx + SCROLLBAR, thumbTop + thumb, 0xFF8A929C);
		}
	}

	/** For tests: the names listed, top first. */
	List<String> names() {
		return this.found.stream().skip(this.first).limit(this.rows).map(Waypoint::shownName).toList();
	}

	/** For tests: how many waypoints the text found, listed or scrolled out of sight. */
	int count() {
		return this.found.size();
	}

	/** For tests: the middle of a listed row, in GUI coordinates. */
	float[] centreOf(int row) {
		return new float[] {this.x + this.width / 2.0F, this.top() + 1 + row * ROW + ROW / 2.0F};
	}
}
