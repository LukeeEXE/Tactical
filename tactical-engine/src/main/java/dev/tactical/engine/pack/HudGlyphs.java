package dev.tactical.engine.pack;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Original pixel art and shapes for the HUD and chat, generated into the resource pack. Each glyph has a private-use
 * character the plugin inserts into text. Any piece can be replaced by dropping a PNG with the same name into
 * {@code resourcepack/assets/tactical/textures/hud/}.
 *
 * <p>Backgrounds are built from WHITE translucent rectangle pieces (1..128 px wide, powers of two). Text colour
 * multiplies glyph colour, so the same pieces give black panels or red/blue team strips. Corners are square.
 */
public final class HudGlyphs {

    /** Where a glyph is drawn; decides its font and vertical placement. */
    public enum Slot { CHAT, BAR_STRIP, BAR_ICON, BAR_PANEL, BAR_SCORE, BAR_TIME, BAR_BOMB, PLANT_BAR, MONEY_PANEL, MONEY_ICON, ACTION_PANEL, TOOLTIP_TAG, BAR_PROGRESS, SPEC_PANEL, SPEC_ICON, TAB_ROW }

    public record Glyph(String name, char ch, Slot slot, int width, int height, BufferedImage image) {
    }

    /**
     * A solid rectangle available in every width from 1 to {@link #RECT_MAX} px as ONE glyph each (codepoint
     * {@code base + width - 1}), so a background is a single quad: no seams between pieces at any GUI scale.
     */
    public record RectSet(String name, char base, Slot slot, int height, int alpha, Shape shape) {
        public RectSet(String name, char base, Slot slot, int height, int alpha) {
            this(name, base, slot, height, alpha, Shape.RECT);
        }

        public char glyph(int width) {
            if (width < 1 || width > RECT_MAX) throw new IllegalArgumentException("rect width 1.." + RECT_MAX + ": " + width);
            return (char) (base + width - 1);
        }
    }

    public static final int RECT_MAX = 256;

    /** RECT: rounded rectangle. POINT_LEFT / POINT_RIGHT: one end cut at 45 degrees to a point (top row longest). */
    public enum Shape { RECT, POINT_LEFT, POINT_RIGHT, BOXED, SLANT_LEFT }

    // ---- private-use characters (stable: the plugin and the pack agree on these)
    public static final char CHAT_KILL = '\uE200', CHAT_ROUND = '\uE201', CHAT_WIN = '\uE202', CHAT_LOSS = '\uE203',
            CHAT_BOMB = '\uE204', CHAT_DEFUSE = '\uE205', CHAT_TIMER = '\uE206', CHAT_WARNING = '\uE207',
            CHAT_COIN = '\uE208', CHAT_KIT = '\uE209', CHAT_INFO = '\uE20A',
            CHAT_ARROW = '\uE20D', STAT_KILLS = '\uE210', STAT_DEATHS = '\uE211',
            STAT_ASSISTS = '\uE212', STAT_DAMAGE = '\uE213', STAT_KDR = '\uE214', CHAT_MVP = '\uE215',
            ROUND_WIN = '\uE216', ROUND_LOSS = '\uE217', ROUND_DIVIDER = '\uE218', CHAT_TEAM = '\uE219';
    public static final char BAR_SKULL = '\uE223';
    /** Mouse icons for item lore usage lines ("Right-Click to Use"). */
    public static final char MOUSE_LEFT = '\uE224', MOUSE_RIGHT = '\uE225';
    /**
     * 8 px item icons for lore (kit utility lists), same line as text. Potions: the bottle, then its liquid overlay
     * (white, tinted with the potion colour) drawn over it.
     */
    public static final char LORE_COBWEB = '\uE250', LORE_TNT = '\uE251', LORE_SPECTRAL_ARROW = '\uE252',
            LORE_GOLDEN_APPLE = '\uE253', LORE_CONSTRUCTION = '\uE254', LORE_SHOT = '\uE255', LORE_SHOT_OVERLAY = '\uE256',
            LORE_POTION = '\uE257', LORE_POTION_OVERLAY = '\uE258', LORE_SPLASH = '\uE259', LORE_SPLASH_OVERLAY = '\uE25A',
            LORE_THROWABLE = '\uE25B', LORE_THROWABLE_OVERLAY = '\uE25C', LORE_TIMED = '\uE25D', LORE_TIMED_OVERLAY = '\uE25E',
            LORE_LINGERING = '\uE25F', LORE_LINGERING_OVERLAY = '\uE260', LORE_SMOKE = '\uE261', LORE_SMOKE_OVERLAY = '\uE262',
            LORE_HEART = '\uE263';
    /** Chat: the kit menu's player icon (kit selection messages) and a check mark (assists). */
    public static final char CHAT_PLAYER = '\uE264', CHAT_CHECK = '\uE265';
    /** The warning icon in its message colours (drawn in their own colours, not tinted). */
    public static final char CHAT_WARNING_AQUA = '\uE266', CHAT_WARNING_RED = '\uE267', CHAT_WARNING_YELLOW = '\uE268';
    /** Money messages (rewards, requests, gifts, refunds): the orange warning art, drawn untinted. */
    public static final char CHAT_MONEY = '\uE269';
    /** Grey messages: the grey warning art, drawn untinted. */
    public static final char CHAT_WARNING_GRAY = '\uE26A';
    /** Tooltip icons of the pulsing and stationary potions (bottle + liquid overlay tinted in the item colour). */
    public static final char LORE_PULSING = '\uE26B', LORE_PULSING_OVERLAY = '\uE26C', LORE_STATIONARY = '\uE26D',
            LORE_STATIONARY_OVERLAY = '\uE26E', LORE_DETONATABLE = '\uE273', LORE_DETONATABLE_OVERLAY = '\uE274';
    /** Title and rank icons for chat and name tags (drawn 7 px tall, like the other chat icons). */
    public static final char TITLE_BETA = '\uE290', TITLE_FESTIVE = '\uE291', RANK_STAFF = '\uE292';
    /** Kill feed: how a player was eliminated (melee, ranged, utility, fall / void). */
    public static final char FEED_MELEE = '\uE26F', FEED_RANGED = '\uE270', FEED_UTILITY = '\uE271', FEED_FALL = '\uE272';
    /** Mouse icons on the second line of the spectator panel (action bar). */
    public static final char SPEC_MOUSE_LEFT = '\uE230', SPEC_MOUSE_RIGHT = '\uE231';
    /** Clickable 49x7 chat buttons (forfeit vote). */
    public static final char CHAT_ACCEPT = '\uE226', CHAT_REJECT = '\uE227', CHAT_IGNORE = '\uE228';
    /** The boss bar's bomb icon at chat size (bomb carrier: over their head and in the tab list, for teammates). */
    public static final char CHAT_BOMB_HUD = '\uE229';
    public static final char MONEY_PANEL = '\uE240', MONEY_COIN = '\uE241';
    /** Plant/defuse progress segments (2x7): empty, half, full. */
    public static final char PLANT_EMPTY = '\uE720', PLANT_HALF = '\uE721', PLANT_FULL = '\uE722', PLANT_MARK = '\uE723';
    public static final int PLANT_SEGMENT = 2;
    /** Large bomb icon on its own boss bar while the bomb is planted. */
    public static final char BAR_BOMB = '\uE710';

    /** Team strip behind the heads (soft; tinted red/blue). */
    /** Team strips with a pointed outer end: left team points left, right team points right. */
    public static final RectSet STRIP_POINT_LEFT = new RectSet("strip_left", '\uEA00', Slot.BAR_STRIP, 10, 0x66, Shape.POINT_LEFT);
    public static final RectSet STRIP_POINT_RIGHT = new RectSet("strip_right", '\uEB00', Slot.BAR_STRIP, 10, 0x66, Shape.POINT_RIGHT);
    /** Extra width of a pointed end (one pixel per row). */
    public static final int STRIP_POINT = 9;
    /** Timer panel (tinted black). */
    public static final RectSet BAR_PANEL = new RectSet("bar_panel", '\uE300', Slot.BAR_PANEL, 13, 0x8C);
    /** Score and timer boxes (tinted black): 10 px, as tall as the team strip behind the heads. */
    public static final RectSet BAR_BOX = new RectSet("bar_box", '\uE500', Slot.BAR_SCORE, 10, 0x8C);
    /** Two-line action-bar hint box (tinted black). */
    public static final RectSet ACTION_PANEL = new RectSet("action_panel", '\uE600', Slot.ACTION_PANEL, 22, 0x8C);
    /** Dark box behind PLANTING / DEFUSING and their bar on the boss bar (under the timer). */
    public static final RectSet PROGRESS_BOX = new RectSet("progress_box", '\uF000', Slot.BAR_PROGRESS, 21, 0x8C);
    /** 1 px lines under the boss bar (timer, players' health), any width: filled part (tinted) and empty part (black, 50 %). */
    public static final RectSet TIME_FILL = new RectSet("time_fill", '\uE800', Slot.BAR_TIME, 1, 0xFF);
    public static final RectSet TIME_EMPTY = new RectSet("time_empty", '\uE900', Slot.BAR_TIME, 1, 0x80);
    /** Item category tag in lore ("UTILITY"): bright 1 px border, translucent fill, tinted per category. */
    public static final RectSet TOOLTIP_TAG = new RectSet("tooltip_tag", '\uEC00', Slot.TOOLTIP_TAG, 9, 0x60, Shape.BOXED);
    /** Spectator panel (head + name, then "<- -> SWITCH PLAYER"), left of the hotbar on the action bar. */
    public static final RectSet SPEC_PANEL = new RectSet("spec_panel", '\uEE00', Slot.SPEC_PANEL, 22, 0x8C);
    /** Light stripe behind one row of the tab list scoreboard (tinted white; the text line's rows -1..6). */
    public static final RectSet TAB_ROW = new RectSet("tab_row", '\uF300', Slot.TAB_ROW, 8, 0x30);
    /** Kill feed victim box (tinted with the victim's team colour): its left edge is slanted to fit against the
     *  killer's pointed {@link #STRIP_POINT_RIGHT} box (row y starts {@code height - y} px in). */
    public static final RectSet FEED_VICTIM = new RectSet("feed_victim", '\uF400', Slot.BAR_STRIP, 10, 0x66, Shape.SLANT_LEFT);
    public static final List<RectSet> RECT_SETS = List.of(TOOLTIP_TAG, STRIP_POINT_LEFT, STRIP_POINT_RIGHT, BAR_PANEL,
            BAR_BOX, ACTION_PANEL, PROGRESS_BOX, TIME_FILL, TIME_EMPTY, SPEC_PANEL, TAB_ROW, FEED_VICTIM);

    public static final int MONEY_PANEL_WIDTH = 46, MONEY_PANEL_HEIGHT = 11;

    private static final Map<Character, Integer> PALETTE = Map.ofEntries(
            Map.entry('k', 0xFF1B1B1F), Map.entry('w', 0xFFF4F4F4), Map.entry('g', 0xFFB8B8C0), Map.entry('G', 0xFF5C5C66),
            Map.entry('y', 0xFFFFD23F), Map.entry('o', 0xFFE0921E), Map.entry('r', 0xFFE5483F), Map.entry('R', 0xFF9E2620),
            Map.entry('b', 0xFF3F7FE5), Map.entry('B', 0xFF1F4FA0), Map.entry('c', 0xFF55E0E0), Map.entry('n', 0xFF5BD158),
            Map.entry('N', 0xFF2E8A2C));

    private HudGlyphs() {
    }

    public static List<Glyph> all() {
        List<Glyph> out = baseGlyphs();
        for (RectSet set : RECT_SETS) {
            for (int w = 1; w <= RECT_MAX; w++) {
                out.add(rect(set.name() + "_" + w, set.glyph(w), set.slot(), w, set.height(), (set.alpha() << 24) | 0xFFFFFF, set.shape()));
            }
        }
        return out;
    }

    /** Every icon glyph (everything except the generated rectangles). */
    private static List<Glyph> baseGlyphs() {
        List<Glyph> out = new ArrayList<>(List.of(
                image("chat_kill", CHAT_KILL, Slot.CHAT, "pack/hud/skull.png"),
                art("chat_round", CHAT_ROUND, Slot.CHAT,
                        "kk......", "knnnnk..", "knnNnnk.", "knnnnnnk", "knnnnk..", "kk......", "k.......", "k......."),
                art("chat_win", CHAT_WIN, Slot.CHAT,
                        "kkkkkkkk", "kyyyyyok", ".kyyyok.", "..kyok..", "...ko...", "...ko...", "..kook..", ".kkkkkk."),
                art("chat_loss", CHAT_LOSS, Slot.CHAT,
                        "kk....kk", "krk..krk", ".krkkrk.", "..krrk..", "..krrk..", ".krkkrk.", "krk..krk", "kk....kk"),
                art("chat_bomb", CHAT_BOMB, Slot.CHAT,
                        "......yo", ".....r..", "..kkkk..", ".kGGGGk.", "kGgGGGGk", "kGGGGGGk", ".kGGGGk.", "..kkkk.."),
                art("chat_defuse", CHAT_DEFUSE, Slot.CHAT,
                        ".kkk....", "kcckk...", "kc.ckk..", "kkckcck.", "..kccck.", "...kcccc", "....kcck", ".....kk."),
                art("chat_timer", CHAT_TIMER, Slot.CHAT,
                        "kkkkkkkk", ".kyyyyk.", "..kyyk..", "...kk...", "...kk...", "..k..k..", ".kyyyyk.", "kkkkkkkk"),
                image("chat_warning", CHAT_WARNING, Slot.CHAT, "pack/hud/warning.png"),
                image("chat_accept", CHAT_ACCEPT, Slot.CHAT, "pack/hud/accept.png"),
                image("chat_reject", CHAT_REJECT, Slot.CHAT, "pack/hud/reject.png"),
                image("chat_ignore", CHAT_IGNORE, Slot.CHAT, "pack/hud/ignore.png"),
                image("chat_bomb_hud", CHAT_BOMB_HUD, Slot.CHAT, "pack/hud/bomb.png"),
                art("chat_coin", CHAT_COIN, Slot.CHAT,
                        "..kkkk..", ".kyyyyk.", "kyywyyok", "kywyyyok", "kyyyyyok", "kyyyyook", ".kooook.", "..kkkk.."),
                art("chat_kit", CHAT_KIT, Slot.CHAT,
                        "...kk...", "...yy...", "kkyyyykk", ".kyyyyk.", "..kyyk..", ".kyyyyk.", ".ky..yk.", ".k....k."),
                art("chat_info", CHAT_INFO, Slot.CHAT,
                        "...kk...", "...cc...", "........", "..kcck..", "...cc...", "...cc...", "..kcck..", "..kkkk.."),
                art("chat_arrow", CHAT_ARROW, Slot.CHAT,
                        "........", "g.......", "g.......", "g.......", "g....g..", "ggggggg.", ".....g..", "........"),
                image("stat_kills", STAT_KILLS, Slot.CHAT, "pack/hud/stat_kills.png"),
                image("stat_deaths", STAT_DEATHS, Slot.CHAT, "pack/hud/stat_deaths.png"),
                image("stat_assists", STAT_ASSISTS, Slot.CHAT, "pack/hud/stat_assists.png"),
                art("stat_damage", STAT_DAMAGE, Slot.CHAT,
                        "........", ".rr.rr..", "rrrrrrr.", "rrrrrrr.", ".rrrrr..", "..rrr...", "...r....", "........"),
                art("stat_kdr", STAT_KDR, Slot.CHAT,
                        "........", "......w.", ".....w..", "....w...", "...w....", "..w.....", ".w......", "........"),
                art("chat_mvp", CHAT_MVP, Slot.CHAT,
                        "...yy...", "...yy...", "yyyyyyyy", ".yyyyyy.", "..yyyy..", ".yy..yy.", ".y....y.", "........"),
                art("round_win", ROUND_WIN, Slot.CHAT,
                        "kkkkkkkk", "kwnnnnwk", "kwnnnnwk", "kwnwwnwk", "kwwnnwwk", "kwnnnnwk", "knnnnnnk", "kkkkkkkk"),
                art("round_loss", ROUND_LOSS, Slot.CHAT,
                        "kkkkkkkk", "krwrrrrk", "krwrrrrk", "krwrrrrk", "krwrrrrk", "krwwwwrk", "krrrrrrk", "kkkkkkkk"),
                art("round_divider", ROUND_DIVIDER, Slot.CHAT,
                        "..g.....", "..g.....", "..g.....", "..g.....", "..g.....", "..g.....", "..g.....", "..g....."),
                // 16x16 light team flag (drawn at letter height); text colour tints it red/blue per team.
                image("chat_team", CHAT_TEAM, Slot.CHAT, "pack/hud/team_flag.png"),
                image("bar_skull", BAR_SKULL, Slot.BAR_ICON, "pack/hud/skull.png"),
                image("bar_bomb", BAR_BOMB, Slot.BAR_BOMB, "pack/hud/bomb.png"),
                rect("money_panel", MONEY_PANEL, Slot.MONEY_PANEL, MONEY_PANEL_WIDTH, MONEY_PANEL_HEIGHT, 0x8C000000),
                image("mouse_left", MOUSE_LEFT, Slot.CHAT, "pack/hud/mouse_left.png"),
                image("mouse_right", MOUSE_RIGHT, Slot.CHAT, "pack/hud/mouse_right.png"),
                image("lore_cobweb", LORE_COBWEB, Slot.CHAT, "pack/hud/lore/cobweb.png"),
                image("lore_tnt", LORE_TNT, Slot.CHAT, "pack/hud/lore/tnt.png"),
                image("lore_spectral_arrow", LORE_SPECTRAL_ARROW, Slot.CHAT, "pack/hud/lore/spectral_arrow.png"),
                image("lore_golden_apple", LORE_GOLDEN_APPLE, Slot.CHAT, "pack/hud/lore/golden_apple.png"),
                image("lore_construction_block", LORE_CONSTRUCTION, Slot.CHAT, "pack/hud/lore/construction_block.png"),
                image("lore_shot", LORE_SHOT, Slot.CHAT, "pack/hud/lore/shot.png"),
                image("lore_shot_overlay", LORE_SHOT_OVERLAY, Slot.CHAT, "pack/hud/lore/shot_overlay.png"),
                image("lore_potion", LORE_POTION, Slot.CHAT, "pack/hud/lore/potion.png"),
                image("lore_potion_overlay", LORE_POTION_OVERLAY, Slot.CHAT, "pack/hud/lore/potion_overlay.png"),
                image("lore_splash", LORE_SPLASH, Slot.CHAT, "pack/hud/lore/splash.png"),
                image("lore_splash_overlay", LORE_SPLASH_OVERLAY, Slot.CHAT, "pack/hud/lore/splash_overlay.png"),
                image("lore_throwable", LORE_THROWABLE, Slot.CHAT, "pack/hud/lore/throwable.png"),
                image("lore_throwable_overlay", LORE_THROWABLE_OVERLAY, Slot.CHAT, "pack/hud/lore/throwable_overlay.png"),
                image("lore_timed", LORE_TIMED, Slot.CHAT, "pack/hud/lore/timed.png"),
                image("lore_timed_overlay", LORE_TIMED_OVERLAY, Slot.CHAT, "pack/hud/lore/timed_overlay.png"),
                image("lore_lingering", LORE_LINGERING, Slot.CHAT, "pack/hud/lore/lingering.png"),
                image("lore_lingering_overlay", LORE_LINGERING_OVERLAY, Slot.CHAT, "pack/hud/lore/lingering_overlay.png"),
                image("lore_smoke", LORE_SMOKE, Slot.CHAT, "pack/hud/lore/smoke.png"),
                image("lore_smoke_overlay", LORE_SMOKE_OVERLAY, Slot.CHAT, "pack/hud/lore/smoke_overlay.png"),
                image("lore_pulsing", LORE_PULSING, Slot.CHAT, "pack/hud/lore/pulsing.png"),
                image("lore_pulsing_overlay", LORE_PULSING_OVERLAY, Slot.CHAT, "pack/hud/lore/pulsing_overlay.png"),
                image("lore_stationary", LORE_STATIONARY, Slot.CHAT, "pack/hud/lore/stationary.png"),
                image("lore_stationary_overlay", LORE_STATIONARY_OVERLAY, Slot.CHAT, "pack/hud/lore/stationary_overlay.png"),
                image("lore_detonatable", LORE_DETONATABLE, Slot.CHAT, "pack/hud/lore/detonatable.png"),
                image("lore_detonatable_overlay", LORE_DETONATABLE_OVERLAY, Slot.CHAT, "pack/hud/lore/detonatable_overlay.png"),
                image("feed_melee", FEED_MELEE, Slot.CHAT, "pack/hud/feed/melee.png"),
                image("feed_ranged", FEED_RANGED, Slot.CHAT, "pack/hud/feed/ranged.png"),
                image("feed_utility", FEED_UTILITY, Slot.CHAT, "pack/hud/feed/utility.png"),
                image("feed_fall", FEED_FALL, Slot.CHAT, "pack/hud/feed/fall.png"),
                image("chat_player", CHAT_PLAYER, Slot.CHAT, "pack/gui/kit_icon.png"),
                image("title_beta", TITLE_BETA, Slot.CHAT, "pack/profile/title_beta_small.png"),
                image("title_festive", TITLE_FESTIVE, Slot.CHAT, "pack/profile/title_festive_small.png"),
                image("rank_staff", RANK_STAFF, Slot.CHAT, "pack/profile/rank_staff.png"),
                image("chat_check", CHAT_CHECK, Slot.CHAT, "pack/hud/chat_tick_small.png"),
                image("chat_warning_aqua", CHAT_WARNING_AQUA, Slot.CHAT, "pack/hud/chat_warning_aqua.png"),
                image("chat_warning_red", CHAT_WARNING_RED, Slot.CHAT, "pack/hud/chat_warning_red.png"),
                image("chat_warning_yellow", CHAT_WARNING_YELLOW, Slot.CHAT, "pack/hud/chat_warning_yellow.png"),
                image("chat_money", CHAT_MONEY, Slot.CHAT, "pack/hud/chat_money.png"),
                image("chat_warning_gray", CHAT_WARNING_GRAY, Slot.CHAT, "pack/hud/chat_warning_gray.png"),
                art("lore_heart", LORE_HEART, Slot.CHAT,
                        ".rr.rr.", "rrrrrRr", "rrrrrRr", ".rrrRr.", "..rRr..", "...r..."),
                image("spec_mouse_left", SPEC_MOUSE_LEFT, Slot.SPEC_ICON, "pack/hud/mouse_left.png"),
                image("spec_mouse_right", SPEC_MOUSE_RIGHT, Slot.SPEC_ICON, "pack/hud/mouse_right.png"),
                art("money_coin", MONEY_COIN, Slot.MONEY_ICON,
                        "..kkkk..", ".kyyyyk.", "kyywyyok", "kywyyyok", "kyyyyyok", "kyyyyook", ".kooook.", "..kkkk..")));
        out.add(image("plant_empty", PLANT_EMPTY, Slot.PLANT_BAR, "pack/hud/plant/empty.png"));
        out.add(image("plant_half", PLANT_HALF, Slot.PLANT_BAR, "pack/hud/plant/half.png"));
        out.add(image("plant_full", PLANT_FULL, Slot.PLANT_BAR, "pack/hud/plant/full.png"));
        out.add(image("plant_mark", PLANT_MARK, Slot.PLANT_BAR, "pack/hud/plant/mark.png"));
        return out;
    }

    private static Glyph art(String name, char ch, Slot slot, String... rows) {
        BufferedImage img = new BufferedImage(rows[0].length(), rows.length, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < rows.length; y++) {
            for (int x = 0; x < rows[y].length(); x++) {
                Integer c = PALETTE.get(rows[y].charAt(x));
                img.setRGB(x, y, c == null ? 0 : c);
            }
        }
        return new Glyph(name, ch, slot, img.getWidth(), img.getHeight(), img);
    }

    /** Chat icons are drawn 7 px tall, the height of chat capitals; images taller than 8 px are scaled to that. */
    public static final int CHAT_ICON_HEIGHT = 7;

    /** A glyph drawn from a PNG bundled in the plugin jar. */
    private static Glyph image(String name, char ch, Slot slot, String resource) {
        try (var in = HudGlyphs.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing bundled HUD image " + resource);
            BufferedImage img = ImageIO.read(in);
            if (slot == Slot.CHAT && img.getHeight() > 8) img = chatCanvas(img);
            return new Glyph(name, ch, slot, img.getWidth(), img.getHeight(), img);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static volatile Map<Character, Integer> chatAdvances;

    /**
     * Horizontal advance of a chat icon in GUI pixels, computed the way the client does it: the last non-empty
     * column, scaled to the drawn height, plus 1.
     */
    public static int chatAdvance(char glyph) {
        Map<Character, Integer> m = chatAdvances;
        if (m == null) {
            Map<Character, Integer> built = new java.util.HashMap<>();
            for (Glyph g : baseGlyphs()) {
                if (g.slot() != Slot.CHAT) continue;
                int drawn = g.height() > 8 ? CHAT_ICON_HEIGHT : 8;
                int ink = 0;
                for (int x = g.image().getWidth() - 1; x >= 0 && ink == 0; x--) {
                    for (int y = 0; y < g.image().getHeight(); y++) if ((g.image().getRGB(x, y) >>> 24) != 0) { ink = x + 1; break; }
                }
                built.put(g.ch(), (int) (0.5 + ink * (drawn / (double) g.image().getHeight())) + 1);
            }
            chatAdvances = m = Map.copyOf(built);
        }
        return m.getOrDefault(glyph, 9);
    }

    /**
     * Crops a large chat icon to its ink and centres it on a square canvas (14 rows = exactly 2:1 at
     * {@value #CHAT_ICON_HEIGHT} px), so every large icon is 7 px wide with a normal 1 px gap after it.
     */
    private static BufferedImage chatCanvas(BufferedImage src) {
        int minX = src.getWidth(), minY = src.getHeight(), maxX = -1, maxY = -1;
        for (int y = 0; y < src.getHeight(); y++) {
            for (int x = 0; x < src.getWidth(); x++) {
                if ((src.getRGB(x, y) >>> 24) != 0) {
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x); minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                }
            }
        }
        if (maxX < 0) return src;
        int w = maxX - minX + 1, h = maxY - minY + 1;
        int canvasH = Math.max(h, 14);
        int canvasW = Math.max(w, canvasH);
        BufferedImage out = new BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_ARGB);
        int ox = (canvasW - w) / 2, oy = (canvasH - h) / 2;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) out.setRGB(ox + x, oy + y, src.getRGB(minX + x, minY + y));
        if (ox > 0) out.setRGB(0, 0, 0x01FFFFFF);               // keep a narrow icon centred: the client measures
        if (canvasW - ox - w > 0) out.setRGB(canvasW - 1, 0, 0x01FFFFFF); // from column 0 to the last non-empty one
        return out;
    }

    /** Solid rectangle with slightly rounded corners (the four corner pixels are left out). */
    private static Glyph rect(String name, char ch, Slot slot, int w, int h, int argb) {
        return rect(name, ch, slot, w, h, argb, Shape.RECT);
    }

    private static Glyph rect(String name, char ch, Slot slot, int w, int h, int argb, Shape shape) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean in = switch (shape) {
                    case RECT -> !(w > 2 && h > 2 && (x == 0 || x == w - 1) && (y == 0 || y == h - 1));
                    // pointed end: row y starts y px in (top row is the longest); the square end keeps rounded corners
                    case POINT_LEFT -> x >= y && !(w > 2 && h > 2 && x == w - 1 && (y == 0 || y == h - 1));
                    case POINT_RIGHT -> x < w - y && !(w > 2 && h > 2 && x == 0 && (y == 0 || y == h - 1));
                    case BOXED -> !(w > 2 && h > 2 && (x == 0 || x == w - 1) && (y == 0 || y == h - 1));
                    case SLANT_LEFT -> x >= h - y && !(w > 2 && h > 2 && x == w - 1 && (y == 0 || y == h - 1));
                };
                boolean border = shape == Shape.BOXED && (x == 0 || x == w - 1 || y == 0 || y == h - 1);
                img.setRGB(x, y, !in ? 0 : border ? (argb | 0xFF000000) : argb);
            }
        }
        return new Glyph(name, ch, slot, w, h, img);
    }

    static byte[] png(BufferedImage img) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Fully transparent boss bar (the WHITE colour): used by the text-only second boss bar row. */
    static BufferedImage bossBarInvisible() {
        return new BufferedImage(182, 5, BufferedImage.TYPE_INT_ARGB);
    }
}
