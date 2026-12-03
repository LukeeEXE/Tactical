package dev.tactical.paper.social;

import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.engine.pack.PackBuilder;
import dev.tactical.paper.arena.ArenaService;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.gui.Icons;
import dev.tactical.paper.gui.Menu;
import dev.tactical.paper.gui.MenuView;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.hud.TextOffsets;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.queue.QueueService;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * The friends menu: a 6-row chest drawn by the title (header with "FRIENDS", the slot panel with the slider, footer).
 * Friends fill the 8x6 grid as heads with a status line under them (green online, orange AFK, grey offline), sorted
 * playing, queueing, online, AFK, offline. Hovering shows name (with title), level and status: mode, standings and
 * time for a match. Left-click spectates a friend in a match, right-click invites to a party, shift + right-click
 * removes the friend. The slider column scrolls by rows: arrows step one row (shift: to the end), the track jumps.
 */
final class FriendsMenu extends Menu {

    /** What the menu reads from other services. */
    record Context(Icons icons, MatchService matches, QueueService queue, AfkService afk, SpectateService spectate,
                   ArenaService arenas, ConfigService config) {
    }

    private static final int COLS = 8, ROWS = 6;
    private static final int UP = 8, DOWN = 53;
    private static final int[] TRACK = {17, 26, 35, 44};
    private static final TextColor HEADER_TEXT = TextColor.color(0xE4E8FA);
    private static final TextColor ORANGE = TextColor.color(0xFF9F1A);

    private final FriendService friends;
    private final Context ctx;
    private final UUID viewerId;
    private int scroll;

    FriendsMenu(FriendService friends, Context ctx, UUID viewer) {
        this.friends = friends;
        this.ctx = ctx;
        this.viewerId = viewer;
    }

    @Override
    public int rows() {
        return 6;
    }

    /** Controls listed in the lower part of the panel: (key, what it does), one line each. */
    private static final String[][] LEGEND = {
            {"Left-click", "spectate"}, {"Right-click", "invite to party"}, {"Shift + Right-click", "remove"},
            {"/friend add <name>", "add a friend"}};
    private static final int LEGEND_TOP = 150, LEGEND_STEP = 12, PANEL_CENTER = 88;

    /**
     * The whole screen, centred on the 222 px chest screen: header at y -17 (x -18), the panel at y 14 (x -12; grid on
     * the chest rows, controls listed below it), footer at y 222 (x -18). The title starts at x 8, y 6.
     */
    @Override
    public Component title(Player viewer) {
        Key font = Key.key("tactical", "gui_shop");
        java.util.function.Function<Character, Component> glyph = c -> Component.text(String.valueOf(c)).font(font);
        var b = Component.text()
                .append(TextOffsets.space(-8 - 18))                        // x -18
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_HEADER))       // 212 + 1 -> x 195
                .append(TextOffsets.space(-195 - 12))                      // x -12
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_BODY))         // 200 + 1 -> x 189
                .append(TextOffsets.space(-189 - 18))                      // x -18
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_FOOTER));      // 212 + 1 -> x 195
        int x = 195;
        for (int i = 0; i < LEGEND.length; i++) {
            String key = LEGEND[i][0], text = "  " + LEGEND[i][1];
            int w = dev.tactical.paper.hud.HudText.vanillaWidth(key) + dev.tactical.paper.hud.HudText.vanillaWidth(text);
            int start = PANEL_CENTER - w / 2;
            int y = LEGEND_TOP + i * LEGEND_STEP + (i == LEGEND.length - 1 ? 6 : 0) - 6;
            b.append(TextOffsets.space(start - x))
                    .append(TextOffsets.vertical(y, Component.text(key, NamedTextColor.WHITE)))
                    .append(TextOffsets.vertical(y, Component.text(text, TextColor.color(0x9A9EB2))));
            x = start + w;
        }
        return b.append(TextOffsets.space(19 - x))                        // x 19: 3 px into the header bar
                .append(Component.text("FRIENDS", HEADER_TEXT).font(Key.key("tactical", "pinch_up_14")))
                .build()
                .color(NamedTextColor.WHITE)
                .shadowColor(ShadowColor.none());
    }

    /** No inventory under this screen: the player's items are hidden while it is open. */
    @Override
    public void onOpen(Player viewer) {
        dev.tactical.paper.item.SmokeVeil.cover(viewer, 54);
    }

    @Override
    public void onClose(Player viewer) {
        Bukkit.getScheduler().runTask(org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(FriendsMenu.class), () -> {
            if (viewer.isOnline()) dev.tactical.paper.item.SmokeVeil.uncover(viewer);
        });
    }

    // ------------------------------------------------------------------ status

    private enum State { PLAYING, SPECTATING, QUEUEING, ONLINE, AFK, OFFLINE }

    private State state(FriendService.Friend f) {
        if (Bukkit.getPlayer(f.id()) == null) return State.OFFLINE;
        if (ctx.matches().matchOf(f.id()).isPresent()) return State.PLAYING;
        if (ctx.spectate().isSpectating(f.id())) return State.SPECTATING;
        if (ctx.afk().isAfk(f.id())) return State.AFK;
        if (ctx.queue().entryOf(f.id()).isPresent()) return State.QUEUEING;
        return State.ONLINE;
    }

    private List<FriendService.Friend> sorted() {
        List<FriendService.Friend> list = new ArrayList<>(friends.friendsOf(viewerId));
        list.sort(Comparator.comparingInt((FriendService.Friend f) -> state(f).ordinal())
                .thenComparing(Comparator.comparingLong(FriendService.Friend::lastSeen).reversed())
                .thenComparing(f -> f.name().toLowerCase(java.util.Locale.ROOT)));
        return list;
    }

    private static Component plain(String s, TextColor c) {
        return Component.text(s, c).decoration(TextDecoration.ITALIC, false);
    }

    private Component modeName(String mode) {
        return ctx.config().mode(mode).map(r -> MiniMessage.miniMessage().deserialize(r.displayName()))
                .orElse(Component.text(mode)).colorIfAbsent(NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false);
    }

    private static String clock(long millis) {
        long s = Math.max(0, millis / 1000);
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%d:%02d", s / 60, s % 60);
    }

    private static String ago(long at) {
        if (at <= 0) return "a while ago";
        long m = (System.currentTimeMillis() - at) / 60_000;
        if (m < 1) return "just now";
        if (m < 60) return m + (m == 1 ? " minute ago" : " minutes ago");
        long h = m / 60;
        if (h < 24) return h + (h == 1 ? " hour ago" : " hours ago");
        long d = h / 24;
        return d + (d == 1 ? " day ago" : " days ago");
    }

    /** The tooltip lines under the name. */
    private List<Component> lore(FriendService.Friend f, State st) {
        List<Component> lore = new ArrayList<>();
        lore.add(plain("Level " + f.level(), NamedTextColor.GRAY));
        lore.add(Component.empty());
        switch (st) {
            case OFFLINE -> lore.add(plain("● Offline", NamedTextColor.GRAY).append(plain(" - last seen " + ago(f.lastSeen()), NamedTextColor.DARK_GRAY)));
            case AFK -> lore.add(plain("● AFK", ORANGE).append(plain(" - in the lobby", NamedTextColor.GRAY)));
            case ONLINE -> lore.add(plain("● Online", NamedTextColor.GREEN).append(plain(" - in the lobby", NamedTextColor.GRAY)));
            case QUEUEING -> ctx.queue().entryOf(f.id()).ifPresent(e -> {
                lore.add(plain("● Online", NamedTextColor.GREEN).append(plain(" - queueing for ", NamedTextColor.GRAY)).append(modeName(e.mode())));
                lore.add(plain("In queue for " + clock(System.currentTimeMillis() - e.queuedAt()), NamedTextColor.GRAY));
            });
            case SPECTATING -> {
                String who = ctx.spectate().watching(f.id()).map(Bukkit::getPlayer).map(Player::getName).orElse("a match");
                lore.add(plain("● Online", NamedTextColor.GREEN).append(plain(" - spectating " + who, NamedTextColor.GRAY)));
            }
            case PLAYING -> ctx.matches().matchOf(f.id()).ifPresent(m -> {
                MatchMember me = m.member(f.id()).orElse(null);
                var team = me == null ? dev.tactical.engine.team.TeamId.A : me.team();
                int a = m.flow().scoreOf(team), b = m.flow().scoreOf(team.other());
                lore.add(plain("● Playing ", NamedTextColor.GREEN).append(modeName(m.rules().id())));
                String map = ctx.arenas().arena(m.id()).map(x -> x.map().name()).orElse(null);
                if (map != null) lore.add(plain("Map: ", NamedTextColor.GRAY).append(plain(map, NamedTextColor.WHITE)));
                TextColor sc = a > b ? NamedTextColor.GREEN : a < b ? NamedTextColor.RED : NamedTextColor.WHITE;
                String standing = a > b ? "Winning" : a < b ? "Losing" : "Tied";
                String phase = switch (m.state()) {
                    case KIT_SELECT, SUDDEN_DEATH_KIT_SELECT -> "picking kits";
                    case HALFTIME -> "halftime";
                    case MATCH_END, POSTGAME -> "match over";
                    default -> m.flow().isSuddenDeathRound() ? "sudden death" : "round " + Math.max(1, m.flow().round());
                };
                lore.add(plain(standing + " ", sc).append(plain(a + " - " + b, sc)).append(plain(" · " + phase, NamedTextColor.GRAY)));
                lore.add(plain("Time: " + clock(System.currentTimeMillis() - m.createdAt()), NamedTextColor.GRAY));
            });
        }
        lore.add(Component.empty());
        if (st == State.PLAYING) lore.add(hint(HudGlyphs.MOUSE_LEFT, "", "to spectate"));
        if (st != State.OFFLINE) lore.add(hint(HudGlyphs.MOUSE_RIGHT, "", "to invite to your party"));
        lore.add(hint(HudGlyphs.MOUSE_RIGHT, "Shift + ", "to remove from friends"));
        return lore;
    }

    private static Component hint(char mouse, String prefix, String text) {
        return Component.text().decoration(TextDecoration.ITALIC, false)
                .append(plain(prefix, NamedTextColor.YELLOW))
                .append(ChatStyle.icon(mouse))
                .append(plain(" " + text, NamedTextColor.YELLOW)).build();
    }

    // ------------------------------------------------------------------ rendering

    @Override
    public void render(Player viewer, MenuView view) {
        List<FriendService.Friend> list = sorted();
        int totalRows = (list.size() + COLS - 1) / COLS;
        int maxScroll = Math.max(0, totalRows - ROWS);
        scroll = Math.max(0, Math.min(scroll, maxScroll));
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                int i = (scroll + r) * COLS + c;
                if (i >= list.size()) continue;
                FriendService.Friend f = list.get(i);
                view.set(r * 9 + c, head(f), click -> onFriendClick(viewer, f, click));
            }
        }
        if (list.isEmpty()) {
            view.set(9 * 2 + 3, ctx.icons().icon("ui.info", plain("No friends yet", NamedTextColor.WHITE),
                    List.of(plain("/friend add <player>", NamedTextColor.GRAY), plain("sends a friend request.", NamedTextColor.GRAY))), click -> { });
        }
        // slider: invisible buttons over the drawn arrows and track, the thumb drawn from the first track slot
        int travel = PackBuilder.FRIENDS_THUMB_TRAVEL;
        int dy = maxScroll == 0 ? 0 : Math.round((float) travel * scroll / maxScroll);
        view.set(UP, blank(), click -> scrollTo(viewer, click.isShiftClick() ? 0 : scroll - 1));
        view.set(DOWN, blank(), click -> scrollTo(viewer, click.isShiftClick() ? Integer.MAX_VALUE : scroll + 1));
        for (int t = 0; t < TRACK.length; t++) {
            final int target = Math.round((float) maxScroll * t / (TRACK.length - 1));
            ItemStack icon = t == 0 ? thumb(dy) : blank();
            view.set(TRACK[t], icon, click -> scrollTo(viewer, target));
        }
    }

    private void scrollTo(Player viewer, int to) {
        int before = scroll;
        scroll = Math.max(0, to);
        // clamped in render
        if (before != scroll) viewer.playSound(viewer, Sound.UI_BUTTON_CLICK, 0.4f, 1.6f);
        friends.refresh(viewer);
    }

    private ItemStack head(FriendService.Friend f) {
        State st = state(f);
        Player online = Bukkit.getPlayer(f.id());
        String name = online != null ? online.getName() : f.name();
        TextColor nameColor = st == State.OFFLINE ? NamedTextColor.GRAY : NamedTextColor.WHITE;
        Component display = PlayerTitles.decorate(f.id(), Component.text(name, nameColor)).decoration(TextDecoration.ITALIC, false);
        ItemStack item = ctx.icons().head(f.id(), name, true, display, lore(f, st));
        String line = switch (st) {
            case OFFLINE -> "offline";
            case AFK -> "afk";
            default -> "online";
        };
        item.setData(DataComponentTypes.ITEM_MODEL, Key.key("tactical", "friend_head_" + line));
        return item;
    }

    private ItemStack blank() {
        ItemStack i = ctx.icons().icon("ui.filler", Component.empty(), List.of());
        i.setData(DataComponentTypes.ITEM_MODEL, Key.key("tactical", "blank"));
        i.setData(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
        return i;
    }

    private ItemStack thumb(int dy) {
        ItemStack i = blank();
        i.setData(DataComponentTypes.ITEM_MODEL, Key.key("tactical", "friends_thumb_" + Math.max(0, Math.min(PackBuilder.FRIENDS_THUMB_TRAVEL, dy))));
        return i;
    }

    private void onFriendClick(Player viewer, FriendService.Friend f, ClickType click) {
        if (click == ClickType.SHIFT_RIGHT) {
            friends.remove(viewer, f.id());
            friends.refresh(viewer);
        } else if (click == ClickType.LEFT || click == ClickType.SHIFT_LEFT) {
            if (ctx.matches().matchOf(f.id()).isEmpty()) {
                viewer.playSound(viewer, Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.8f);
                return;
            }
            if (ctx.spectate().isSpectating(viewer.getUniqueId())) ctx.spectate().stop(viewer, null);
            viewer.closeInventory();
            ctx.spectate().spectate(viewer, f.id());
        } else if (click == ClickType.RIGHT) {
            friends.inviteToParty(viewer, f);
        }
    }
}
