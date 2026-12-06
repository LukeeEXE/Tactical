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
                   ArenaService arenas, ConfigService config, dev.tactical.paper.gui.MenuService menus) {
    }

    private static final int COLS = 8, ROWS = 6;
    private static final int UP = 8, DOWN = 53;
    private static final int[] TRACK = {17, 26, 35, 44};
    private static final TextColor HEADER_TEXT = TextColor.color(0xE4E8FA);

    private final FriendService friends;
    private final Context ctx;
    private final UUID viewerId;
    /** Opened from the party menu's empty slot: clicking a friend invites them. */
    private final boolean inviteMode;
    private int scroll;

    FriendsMenu(FriendService friends, Context ctx, UUID viewer, boolean inviteMode) {
        this.friends = friends;
        this.ctx = ctx;
        this.viewerId = viewer;
        this.inviteMode = inviteMode;
    }

    @Override
    public int rows() {
        return 6;
    }

    /** Header at x -18 / y -17, panel at x -12 / y 14 (grid on the chest rows), footer under it; title starts at x 8. */
    @Override
    public Component title(Player viewer) {
        Key font = Key.key("tactical", "gui_shop");
        java.util.function.Function<Character, Component> glyph = c -> Component.text(String.valueOf(c)).font(font);
        return Component.text()
                .append(TextOffsets.space(-8 - 18))                        // x -18
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_HEADER))       // 212 + 1 -> x 195
                .append(TextOffsets.space(-195 - 12))                      // x -12
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_BODY))         // 200 + 1 -> x 189
                .append(TextOffsets.space(-189 - 18))                      // x -18
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_FOOTER))       // 212 + 1 -> x 195
                .append(TextOffsets.space(-11 - 195))                      // x -11: header icon box
                .append(glyph.apply(PackBuilder.GUI_KIT_ICON))             // player icon, 16 + 1 -> x 6
                .append(TextOffsets.space(19 - 6))                         // x 19: 3 px into the header bar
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

    private PlayerCard.State state(FriendService.Friend f) {
        return PlayerCard.state(ctx, f.id());
    }

    private List<FriendService.Friend> sorted() {
        List<FriendService.Friend> list = new ArrayList<>(friends.friendsOf(viewerId));
        list.sort(Comparator.comparingInt((FriendService.Friend f) -> state(f).ordinal())
                .thenComparing(Comparator.comparingLong(FriendService.Friend::lastSeen).reversed())
                .thenComparing(f -> f.name().toLowerCase(java.util.Locale.ROOT)));
        return list;
    }

    private static Component plain(String s, TextColor c) {
        return PlayerCard.plain(s, c);
    }

    /** The tooltip lines under the name, with this menu's click hints. */
    private List<Component> lore(FriendService.Friend f, PlayerCard.State st) {
        List<Component> lore = PlayerCard.lore(ctx, f.id(), f.level(), f.lastSeen(), st);
        lore.add(Component.empty());
        if (inviteMode) {
            if (st != PlayerCard.State.OFFLINE) lore.add(PlayerCard.left("to invite to your party"));
        } else {
            if (st == PlayerCard.State.PLAYING) lore.add(PlayerCard.left("to spectate"));
            lore.add(PlayerCard.right("to view their profile"));
        }
        lore.add(PlayerCard.shiftRight("to remove from friends"));
        return lore;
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
        PlayerCard.State st = state(f);
        Player online = Bukkit.getPlayer(f.id());
        return PlayerCard.head(ctx, f.id(), online != null ? online.getName() : f.name(), st, lore(f, st));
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
        } else if (inviteMode && (click == ClickType.LEFT || click == ClickType.RIGHT)) {
            friends.inviteToParty(viewer, f);
        } else if (click == ClickType.LEFT || click == ClickType.SHIFT_LEFT) {
            if (ctx.matches().matchOf(f.id()).isEmpty()) {
                viewer.playSound(viewer, Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.8f);
                return;
            }
            if (ctx.spectate().isSpectating(viewer.getUniqueId())) ctx.spectate().stop(viewer, null);
            viewer.closeInventory();
            ctx.spectate().spectate(viewer, f.id());
        } else if (click == ClickType.RIGHT) {
            dev.tactical.paper.profile.ProfileUi.open(viewer, f.id()); // their profile (party invite is on it)
        }
    }
}
