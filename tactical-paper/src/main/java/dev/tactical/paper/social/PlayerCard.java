package dev.tactical.paper.social;

import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.match.MatchMember;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A player as shown in the friends and party menus: head with a status line under it (green online, orange AFK,
 * grey offline) and a tooltip with name (and title), level and what they are doing (lobby, queueing, spectating,
 * playing: mode, map, standings, round, time; offline: last seen). Each menu adds its own click hints.
 */
final class PlayerCard {

    enum State { PLAYING, SPECTATING, QUEUEING, ONLINE, AFK, OFFLINE }

    static final TextColor ORANGE = TextColor.color(0xFF9F1A);

    private PlayerCard() {
    }

    static State state(FriendsMenu.Context ctx, UUID id) {
        if (Bukkit.getPlayer(id) == null) return State.OFFLINE;
        if (ctx.matches().matchOf(id).isPresent()) return State.PLAYING;
        if (ctx.spectate().isSpectating(id)) return State.SPECTATING;
        if (ctx.afk().isAfk(id)) return State.AFK;
        if (ctx.queue().entryOf(id).isPresent()) return State.QUEUEING;
        return State.ONLINE;
    }

    static Component plain(String s, TextColor c) {
        return Component.text(s, c).decoration(TextDecoration.ITALIC, false);
    }

    private static Component modeName(FriendsMenu.Context ctx, String mode) {
        return ctx.config().mode(mode).map(r -> MiniMessage.miniMessage().deserialize(r.displayName()))
                .orElse(Component.text(mode)).colorIfAbsent(NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false);
    }

    static String clock(long millis) {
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

    /** Level and status lines (no click hints). */
    static List<Component> lore(FriendsMenu.Context ctx, UUID id, int level, long lastSeen, State st) {
        List<Component> lore = new ArrayList<>();
        lore.add(plain("Level " + level, NamedTextColor.GRAY));
        lore.add(Component.empty());
        switch (st) {
            case OFFLINE -> lore.add(plain("● Offline", NamedTextColor.GRAY).append(plain(" - last seen " + ago(lastSeen), NamedTextColor.DARK_GRAY)));
            case AFK -> lore.add(plain("● AFK", ORANGE).append(plain(" - in the lobby", NamedTextColor.GRAY)));
            case ONLINE -> lore.add(plain("● Online", NamedTextColor.GREEN).append(plain(" - in the lobby", NamedTextColor.GRAY)));
            case QUEUEING -> ctx.queue().entryOf(id).ifPresent(e -> {
                lore.add(plain("● Online", NamedTextColor.GREEN).append(plain(" - queueing for ", NamedTextColor.GRAY)).append(modeName(ctx, e.mode())));
                lore.add(plain("In queue for " + clock(System.currentTimeMillis() - e.queuedAt()), NamedTextColor.GRAY));
            });
            case SPECTATING -> {
                String who = ctx.spectate().watching(id).map(Bukkit::getPlayer).map(Player::getName).orElse("a match");
                lore.add(plain("● Online", NamedTextColor.GREEN).append(plain(" - spectating " + who, NamedTextColor.GRAY)));
            }
            case PLAYING -> ctx.matches().matchOf(id).ifPresent(m -> {
                MatchMember me = m.member(id).orElse(null);
                var team = me == null ? dev.tactical.engine.team.TeamId.A : me.team();
                int a = m.flow().scoreOf(team), b = m.flow().scoreOf(team.other());
                lore.add(plain("● Playing ", NamedTextColor.GREEN).append(modeName(ctx, m.rules().id())));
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
        return lore;
    }

    static Component hint(char mouse, String prefix, String text) {
        return Component.text().decoration(TextDecoration.ITALIC, false)
                .append(plain(prefix, NamedTextColor.YELLOW))
                .append(ChatStyle.icon(mouse))
                .append(plain(" " + text, NamedTextColor.YELLOW)).build();
    }

    static Component left(String text) {
        return hint(HudGlyphs.MOUSE_LEFT, "", text);
    }

    static Component right(String text) {
        return hint(HudGlyphs.MOUSE_RIGHT, "", text);
    }

    static Component shiftRight(String text) {
        return hint(HudGlyphs.MOUSE_RIGHT, "Shift + ", text);
    }

    /** The head item with the status line under it; {@code lore} is the full tooltip under the name. */
    static ItemStack head(FriendsMenu.Context ctx, UUID id, String name, State st, List<Component> lore) {
        TextColor nameColor = st == State.OFFLINE ? NamedTextColor.GRAY : NamedTextColor.WHITE;
        Component display = PlayerTitles.decorate(id, Component.text(name, nameColor)).decoration(TextDecoration.ITALIC, false);
        ItemStack item = ctx.icons().head(id, name, true, display, lore);
        String line = switch (st) {
            case OFFLINE -> "offline";
            case AFK -> "afk";
            default -> "online";
        };
        item.setData(DataComponentTypes.ITEM_MODEL, Key.key("tactical", "friend_head_" + line));
        return item;
    }
}
