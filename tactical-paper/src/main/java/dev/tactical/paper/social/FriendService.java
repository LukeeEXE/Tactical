package dev.tactical.paper.social;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.gui.MenuService;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.player.PlayerService;
import dev.tactical.paper.storage.Database;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.nbt.api.BinaryTagHolder;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Friends ({@code /friend}): requests (chat message with ACCEPT / REJECT buttons, 5 minutes to answer, both players
 * online), the friends menu ({@link FriendsMenu}: status, match standings, spectate, party invite, remove), online /
 * offline notices, and {@code /block} (no friend requests from that player; offers to {@code /ignore} them too).
 * Friendships and blocks are stored in SQLite (V4); online players' lists are cached.
 */
public final class FriendService implements Service, Listener {

    public static final int MAX_FRIENDS = 100;
    public static final long REQUEST_MILLIS = 5 * 60_000L;
    public static final Key CLICK = Key.key("tactical", "friend");

    /** A friend as listed: name and level from the last time they were seen. */
    public record Friend(UUID id, String name, int level, long lastSeen, long since) {
    }

    private record Request(UUID from, String fromName, long expires) {
    }

    private final Plugin plugin;
    private final Database db;
    private final PlayerService players;
    private final IgnoreService ignores;
    private final MenuService menus;
    private final Map<UUID, Map<UUID, Friend>> friends = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> blocked = new ConcurrentHashMap<>();
    /** target -> requester -> request. */
    private final Map<UUID, Map<UUID, Request>> requests = new HashMap<>();
    private FriendsMenu.Context menuContext;
    /** Sends a party invite (parties: Phase 4.2); null until parties exist. */
    private volatile java.util.function.BiConsumer<Player, UUID> partyInvite;
    private BukkitTask task;

    public FriendService(Plugin plugin, Database db, PlayerService players, IgnoreService ignores, MenuService menus) {
        this.plugin = plugin;
        this.db = db;
        this.players = players;
        this.ignores = ignores;
        this.menus = menus;
    }

    /** What the friends menu needs from other services (set before enable). */
    public void setMenuContext(FriendsMenu.Context ctx) {
        this.menuContext = ctx.menus() != null ? ctx : new FriendsMenu.Context(ctx.icons(), ctx.matches(), ctx.queue(),
                ctx.afk(), ctx.spectate(), ctx.arenas(), ctx.config(), menus);
    }

    /** The menu's view of the other services (FriendsMenu.Context is package-private). */
    public static FriendsMenu.Context menuContext(dev.tactical.paper.gui.Icons icons, dev.tactical.paper.match.MatchService matches,
                                                  dev.tactical.paper.queue.QueueService queue, AfkService afk, SpectateService spectate,
                                                  dev.tactical.paper.arena.ArenaService arenas, dev.tactical.paper.config.ConfigService config) {
        return new FriendsMenu.Context(icons, matches, queue, afk, spectate, arenas, config, null);
    }

    public void setPartyInvite(java.util.function.BiConsumer<Player, UUID> invite) {
        this.partyInvite = invite;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (Player p : Bukkit.getOnlinePlayers()) load(p.getUniqueId(), false);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
    }

    // ------------------------------------------------------------------ queries

    public boolean areFriends(UUID a, UUID b) {
        Map<UUID, Friend> m = friends.get(a);
        if (m != null) return m.containsKey(b);
        Map<UUID, Friend> n = friends.get(b);
        return n != null && n.containsKey(a);
    }

    public List<Friend> friendsOf(UUID player) {
        return new ArrayList<>(friends.getOrDefault(player, Map.of()).values());
    }

    // ------------------------------------------------------------------ loading and notices

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        load(e.getPlayer().getUniqueId(), true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Map<UUID, Friend>> en : friends.entrySet()) {
            Friend f = en.getValue().get(id);
            if (f == null) continue;
            en.getValue().put(id, new Friend(id, p.getName(), f.level(), now, f.since()));
            Player o = Bukkit.getPlayer(en.getKey());
            if (o != null && o != p) o.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GRAY,
                    Component.text().append(name(id, p.getName(), NamedTextColor.GRAY))
                            .append(Component.text(" went offline.", NamedTextColor.GRAY)).build()));
        }
        friends.remove(id);
        blocked.remove(id);
        requests.remove(id);
        for (Map<UUID, Request> m : requests.values()) m.remove(id);
    }

    private void load(UUID id, boolean announce) {
        db.async(c -> new Object[]{readFriends(c, id), readBlocks(c, id)}).thenAcceptAsync(r -> {
            Player p = Bukkit.getPlayer(id);
            if (p == null) return;
            @SuppressWarnings("unchecked") Map<UUID, Friend> f = (Map<UUID, Friend>) r[0];
            @SuppressWarnings("unchecked") Set<UUID> b = (Set<UUID>) r[1];
            friends.put(id, f);
            blocked.put(id, b);
            if (!announce) return;
            int online = 0;
            for (UUID fid : f.keySet()) {
                Player o = Bukkit.getPlayer(fid);
                if (o == null) continue;
                online++;
                o.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GREEN, Component.text()
                        .append(name(id, p.getName(), NamedTextColor.WHITE))
                        .append(Component.text(" is now online.", NamedTextColor.GREEN)).build()));
            }
            if (!f.isEmpty()) p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GRAY, Component.text(
                    online + " of your " + f.size() + (f.size() == 1 ? " friend is" : " friends are") + " online. ", NamedTextColor.GRAY)
                    .append(Component.text("/friend", NamedTextColor.WHITE).clickEvent(ClickEvent.runCommand("/friend")))));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private static Map<UUID, Friend> readFriends(Connection c, UUID id) throws SQLException {
        Map<UUID, Friend> out = new ConcurrentHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT f.friend_uuid, COALESCE(p.last_name, '?'), COALESCE(p.level, 1), COALESCE(p.last_seen, 0), f.since
                FROM friends f LEFT JOIN players p ON p.uuid = f.friend_uuid WHERE f.uuid = ?""")) {
            ps.setString(1, id.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID fid = UUID.fromString(rs.getString(1));
                    out.put(fid, new Friend(fid, rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getLong(5)));
                }
            }
        }
        return out;
    }

    private static Set<UUID> readBlocks(Connection c, UUID id) throws SQLException {
        Set<UUID> out = ConcurrentHashMap.newKeySet();
        try (PreparedStatement ps = c.prepareStatement("SELECT blocked_uuid FROM friend_blocks WHERE uuid = ?")) {
            ps.setString(1, id.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(UUID.fromString(rs.getString(1)));
            }
        }
        return out;
    }

    /** The player's name with their title (if titles exist). */
    static Component name(UUID id, String name, NamedTextColor color) {
        return PlayerTitles.decorate(id, Component.text(name, color));
    }

    private void tick() {
        long now = System.currentTimeMillis();
        for (Map<UUID, Request> m : requests.values()) m.values().removeIf(r -> r.expires() < now);
        requests.values().removeIf(Map::isEmpty);
        menus.refreshWhere(m -> m instanceof FriendsMenu);
    }

    // ------------------------------------------------------------------ requests

    private void add(Player p, String targetName) {
        Player t = Bukkit.getPlayerExact(targetName);
        if (t == null) {
            fail(p, targetName + " is not online. Friend requests can only be sent to online players.");
            return;
        }
        UUID me = p.getUniqueId(), them = t.getUniqueId();
        if (me.equals(them)) {
            fail(p, "You cannot add yourself.");
            return;
        }
        if (areFriends(me, them)) {
            fail(p, t.getName() + " is already your friend.");
            return;
        }
        if (blocked.getOrDefault(me, Set.of()).contains(them)) {
            fail(p, "You blocked " + t.getName() + ". /unblock " + t.getName() + " first.");
            return;
        }
        if (blocked.getOrDefault(them, Set.of()).contains(me) || ignores.ignores(them, me)) {
            fail(p, t.getName() + " is not accepting friend requests from you.");
            return;
        }
        if (friendsOf(me).size() >= MAX_FRIENDS) {
            fail(p, "You already have " + MAX_FRIENDS + " friends.");
            return;
        }
        if (friendsOf(them).size() >= MAX_FRIENDS) {
            fail(p, t.getName() + " cannot have more friends.");
            return;
        }
        Request back = requests.getOrDefault(me, Map.of()).get(them);
        if (back != null) { // they already asked you: this is a yes
            accept(p, them);
            return;
        }
        Map<UUID, Request> theirs = requests.computeIfAbsent(them, k -> new HashMap<>());
        if (theirs.containsKey(me)) {
            fail(p, "You already sent " + t.getName() + " a friend request.");
            return;
        }
        theirs.put(me, new Request(me, p.getName(), System.currentTimeMillis() + REQUEST_MILLIS));
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GREEN, Component.text()
                .append(Component.text("Friend request sent to ", NamedTextColor.GRAY))
                .append(name(them, t.getName(), NamedTextColor.WHITE))
                .append(Component.text(". It expires in 5 minutes.", NamedTextColor.GRAY)).build()));
        t.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GREEN, Component.text()
                .append(name(me, p.getName(), NamedTextColor.WHITE))
                .append(Component.text(" sent you a friend request.", NamedTextColor.GRAY)).build()));
        t.sendMessage(Component.text()
                .append(button(HudGlyphs.CHAT_ACCEPT, "accept " + me, "Accept " + p.getName() + "'s friend request", NamedTextColor.GREEN))
                .append(Component.text(" "))
                .append(button(HudGlyphs.CHAT_REJECT, "deny " + me, "Reject the friend request", NamedTextColor.RED))
                .build());
        t.playSound(t, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 1.6f);
    }

    /** A chat button: a custom click (no "run this command?" confirmation screen). */
    private static Component button(char glyph, String action, String hover, NamedTextColor color) {
        return ChatStyle.icon(glyph)
                .clickEvent(ClickEvent.custom(CLICK, BinaryTagHolder.binaryTagHolder("\"" + action + "\"")))
                .hoverEvent(HoverEvent.showText(Component.text(hover, color)));
    }

    @EventHandler
    public void onClick(PlayerCustomClickEvent e) {
        if (!CLICK.equals(e.getIdentifier()) || e.getTag() == null) return;
        if (!(e.getCommonConnection() instanceof io.papermc.paper.connection.PlayerGameConnection game)) return;
        Player p = game.getPlayer();
        String raw = e.getTag().string().trim();
        if (raw.length() >= 2 && (raw.startsWith("\"") || raw.startsWith("'"))) raw = raw.substring(1, raw.length() - 1);
        String[] parts = raw.split(" ");
        if (parts.length != 2) return;
        UUID other;
        try {
            other = UUID.fromString(parts[1]);
        } catch (IllegalArgumentException ex) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            switch (parts[0]) {
                case "accept" -> accept(p, other);
                case "deny" -> deny(p, other);
                case "ignore" -> {
                    Player o = Bukkit.getPlayer(other);
                    String n = o != null ? o.getName() : friends.getOrDefault(p.getUniqueId(), Map.of()).containsKey(other)
                            ? friends.get(p.getUniqueId()).get(other).name() : other.toString();
                    if (!ignores.ignores(p.getUniqueId(), other)) ignores.ignore(p, other, n);
                }
                default -> { }
            }
        });
    }

    private void accept(Player p, UUID from) {
        Request r = requests.getOrDefault(p.getUniqueId(), Map.of()).get(from);
        if (r == null) {
            fail(p, "That friend request is no longer valid.");
            return;
        }
        requests.get(p.getUniqueId()).remove(from);
        requests.getOrDefault(from, new HashMap<>()).remove(p.getUniqueId());
        if (areFriends(p.getUniqueId(), from)) return;
        long now = System.currentTimeMillis();
        UUID me = p.getUniqueId();
        db.transaction(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT OR IGNORE INTO friends (uuid, friend_uuid, since) VALUES (?, ?, ?)")) {
                for (UUID[] pair : new UUID[][]{{me, from}, {from, me}}) {
                    ps.setString(1, pair[0].toString());
                    ps.setString(2, pair[1].toString());
                    ps.setLong(3, now);
                    ps.addBatch();
                }
                return ps.executeBatch();
            }
        }).thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> { // reload: names and levels from the database
            load(me, false);
            if (Bukkit.getPlayer(from) != null) load(from, false);
        }));
        Player o = Bukkit.getPlayer(from);
        friends.computeIfAbsent(me, k -> new ConcurrentHashMap<>()).put(from,
                new Friend(from, o != null ? o.getName() : r.fromName(), 1, now, now));
        Map<UUID, Friend> theirs = friends.get(from);
        if (theirs != null) theirs.put(me, new Friend(me, p.getName(), 1, now, now));
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN, Component.text()
                .append(Component.text("You are now friends with ", NamedTextColor.GREEN))
                .append(name(from, o != null ? o.getName() : r.fromName(), NamedTextColor.WHITE))
                .append(Component.text(".", NamedTextColor.GREEN)).build()));
        if (o != null) {
            o.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN, Component.text()
                    .append(name(me, p.getName(), NamedTextColor.WHITE))
                    .append(Component.text(" accepted your friend request.", NamedTextColor.GREEN)).build()));
            o.playSound(o, Sound.ENTITY_PLAYER_LEVELUP, 0.5f, 1.6f);
        }
        p.playSound(p, Sound.ENTITY_PLAYER_LEVELUP, 0.5f, 1.6f);
    }

    private void deny(Player p, UUID from) {
        Map<UUID, Request> mine = requests.get(p.getUniqueId());
        Request r = mine == null ? null : mine.remove(from);
        if (r == null) {
            fail(p, "That friend request is no longer valid.");
            return;
        }
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GRAY,
                Component.text("Friend request from " + r.fromName() + " rejected.", NamedTextColor.GRAY)));
    }

    private Optional<Friend> friendByName(Player p, String name) {
        for (Friend f : friendsOf(p.getUniqueId())) if (f.name().equalsIgnoreCase(name)) return Optional.of(f);
        Player o = Bukkit.getPlayerExact(name);
        if (o != null) return Optional.ofNullable(friends.getOrDefault(p.getUniqueId(), Map.of()).get(o.getUniqueId()));
        return Optional.empty();
    }

    /** Removes a friendship (both directions), with feedback to {@code p}. */
    public void remove(Player p, UUID friend) {
        Friend f = friends.getOrDefault(p.getUniqueId(), Map.of()).get(friend);
        if (f == null) {
            fail(p, "That player is not your friend.");
            return;
        }
        unfriend(p.getUniqueId(), friend);
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GRAY, Component.text()
                .append(Component.text(f.name(), NamedTextColor.WHITE))
                .append(Component.text(" was removed from your friends.", NamedTextColor.GRAY)).build()));
        p.playSound(p, Sound.UI_BUTTON_CLICK, 0.6f, 0.8f);
    }

    private void unfriend(UUID a, UUID b) {
        Map<UUID, Friend> ma = friends.get(a), mb = friends.get(b);
        if (ma != null) ma.remove(b);
        if (mb != null) mb.remove(a);
        db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM friends WHERE (uuid = ? AND friend_uuid = ?) OR (uuid = ? AND friend_uuid = ?)")) {
                ps.setString(1, a.toString());
                ps.setString(2, b.toString());
                ps.setString(3, b.toString());
                ps.setString(4, a.toString());
                return ps.executeUpdate();
            }
        });
    }

    // ------------------------------------------------------------------ block

    private CompletableFuture<Optional<UUID>> resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(Optional.of(online.getUniqueId()));
        return players.findByName(name);
    }

    private void block(Player p, String name) {
        resolve(name).thenAcceptAsync(found -> {
            if (!p.isOnline()) return;
            if (found.isEmpty()) {
                fail(p, "No player called '" + name + "' has played here.");
                return;
            }
            UUID me = p.getUniqueId(), them = found.get();
            Player t = Bukkit.getPlayer(them);
            String shown = t != null ? t.getName() : name;
            if (me.equals(them)) {
                fail(p, "You cannot block yourself.");
                return;
            }
            Set<UUID> mine = blocked.computeIfAbsent(me, k -> ConcurrentHashMap.newKeySet());
            if (!mine.add(them)) {
                fail(p, "You already blocked " + shown + ". /unblock " + shown + " to undo.");
                return;
            }
            db.async(c -> {
                try (PreparedStatement ps = c.prepareStatement("INSERT OR IGNORE INTO friend_blocks (uuid, blocked_uuid, created_at) VALUES (?, ?, ?)")) {
                    ps.setString(1, me.toString());
                    ps.setString(2, them.toString());
                    ps.setLong(3, System.currentTimeMillis());
                    return ps.executeUpdate();
                }
            });
            requests.getOrDefault(me, new HashMap<>()).remove(them);
            requests.getOrDefault(them, new HashMap<>()).remove(me);
            boolean wasFriend = areFriends(me, them);
            if (wasFriend) unfriend(me, them);
            p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_WARNING_RED, NamedTextColor.RED, Component.text()
                    .append(Component.text("You blocked ", NamedTextColor.GRAY))
                    .append(Component.text(shown, NamedTextColor.WHITE))
                    .append(Component.text(": they can no longer send you friend requests"
                            + (wasFriend ? " and were removed from your friends" : "") + ". ", NamedTextColor.GRAY))
                    .append(Component.text("/unblock " + shown, NamedTextColor.WHITE))
                    .append(Component.text(" to undo.", NamedTextColor.GRAY)).build()));
            if (!ignores.ignores(me, them)) {
                p.sendMessage(Component.text()
                        .append(Component.text("Also ignore them (no chat, invites or voice)? ", NamedTextColor.GRAY))
                        .append(button(HudGlyphs.CHAT_IGNORE, "ignore " + them, "Ignore " + shown, NamedTextColor.RED))
                        .build());
            }
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private void unblock(Player p, String name) {
        resolve(name).thenAcceptAsync(found -> {
            if (!p.isOnline()) return;
            Set<UUID> mine = blocked.getOrDefault(p.getUniqueId(), Set.of());
            if (found.isEmpty() || !mine.contains(found.get())) {
                fail(p, "You have not blocked '" + name + "'.");
                return;
            }
            UUID them = found.get();
            mine.remove(them);
            db.async(c -> {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM friend_blocks WHERE uuid = ? AND blocked_uuid = ?")) {
                    ps.setString(1, p.getUniqueId().toString());
                    ps.setString(2, them.toString());
                    return ps.executeUpdate();
                }
            });
            p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.GRAY,
                    Component.text(name + " can send you friend requests again.", NamedTextColor.GRAY)));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private static void fail(Player p, String message) {
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_WARNING_RED, NamedTextColor.RED, Component.text(message, NamedTextColor.RED)));
    }

    // ------------------------------------------------------------------ menu actions

    public void openMenu(Player p) {
        openMenu(p, false);
    }

    /** {@code invite}: opened from the party menu, clicking a friend invites them to the party. */
    public void openMenu(Player p, boolean invite) {
        if (menuContext == null) return;
        menus.open(p, new FriendsMenu(this, menuContext, p.getUniqueId(), invite));
    }

    FriendsMenu.Context menuContext() {
        return menuContext;
    }

    /** Sends a friend request (as {@code /friend add}). */
    public void sendRequest(Player p, String targetName) {
        add(p, targetName);
    }

    /** Whether {@code from} has a pending friend request to {@code to}. */
    public boolean requested(UUID from, UUID to) {
        return requests.getOrDefault(to, Map.of()).containsKey(from);
    }

    void refresh(Player p) {
        menus.refresh(p);
    }

    void inviteToParty(Player p, Friend f) {
        java.util.function.BiConsumer<Player, UUID> invite = partyInvite;
        if (Bukkit.getPlayer(f.id()) == null) {
            fail(p, f.name() + " is offline.");
            return;
        }
        if (invite == null) {
            p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_INFO, NamedTextColor.AQUA,
                    Component.text("Parties are coming in the next update.", NamedTextColor.GRAY)));
            return;
        }
        if (ignores.ignores(f.id(), p.getUniqueId())) { // they ignore you: invites never reach them (they are not told)
            p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN,
                    Component.text("Party invite sent to " + f.name() + ".", NamedTextColor.GRAY)));
            return;
        }
        invite.accept(p, f.id());
    }

    // ------------------------------------------------------------------ commands

    private SuggestionProvider<CommandSourceStack> onlineOthers() {
        return (ctx, b) -> {
            Player self = ctx.getSource().getExecutor() instanceof Player pl ? pl : null;
            for (Player o : Bukkit.getOnlinePlayers()) {
                if (o == self || (self != null && areFriends(self.getUniqueId(), o.getUniqueId()))) continue;
                if (o.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
            }
            return b.buildFuture();
        };
    }

    private SuggestionProvider<CommandSourceStack> friendNames() {
        return (ctx, b) -> {
            if (ctx.getSource().getExecutor() instanceof Player self) {
                for (Friend f : friendsOf(self.getUniqueId())) {
                    if (f.name().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(f.name());
                }
            }
            return b.buildFuture();
        };
    }

    private SuggestionProvider<CommandSourceStack> requesters() {
        return (ctx, b) -> {
            if (ctx.getSource().getExecutor() instanceof Player self) {
                for (Request r : requests.getOrDefault(self.getUniqueId(), Map.of()).values()) {
                    if (r.fromName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(r.fromName());
                }
            }
            return b.buildFuture();
        };
    }

    private static RequiredArgumentBuilder<CommandSourceStack, String> player(SuggestionProvider<CommandSourceStack> s,
                                                                              java.util.function.BiConsumer<Player, String> action) {
        return Commands.argument("player", StringArgumentType.word()).suggests(s).executes(ctx -> {
            action.accept((Player) ctx.getSource().getExecutor(), StringArgumentType.getString(ctx, "player"));
            return 1;
        });
    }

    private Optional<UUID> requestFrom(Player p, String name) {
        for (Request r : requests.getOrDefault(p.getUniqueId(), Map.of()).values()) {
            if (r.fromName().equalsIgnoreCase(name)) return Optional.of(r.from());
        }
        return Optional.empty();
    }

    /** {@code /friend [add|remove|accept|deny|list] <player>}, {@code /block}, {@code /unblock}. */
    public List<LiteralCommandNode<CommandSourceStack>> commands() {
        Consumer<Player> open = this::openMenu;
        LiteralCommandNode<CommandSourceStack> friend = Commands.literal("friend")
                .requires(src -> src.getExecutor() instanceof Player)
                .executes(ctx -> {
                    open.accept((Player) ctx.getSource().getExecutor());
                    return 1;
                })
                .then(Commands.literal("list").executes(ctx -> {
                    open.accept((Player) ctx.getSource().getExecutor());
                    return 1;
                }))
                .then(Commands.literal("add").then(player(onlineOthers(), this::add)))
                .then(Commands.literal("remove").then(player(friendNames(), (p, n) -> friendByName(p, n)
                        .ifPresentOrElse(f -> remove(p, f.id()), () -> fail(p, n + " is not your friend.")))))
                .then(Commands.literal("accept").then(player(requesters(), (p, n) -> requestFrom(p, n)
                        .ifPresentOrElse(id -> accept(p, id), () -> fail(p, "You have no friend request from " + n + ".")))))
                .then(Commands.literal("deny").then(player(requesters(), (p, n) -> requestFrom(p, n)
                        .ifPresentOrElse(id -> deny(p, id), () -> fail(p, "You have no friend request from " + n + ".")))))
                .build();
        LiteralCommandNode<CommandSourceStack> block = Commands.literal("block")
                .requires(src -> src.getExecutor() instanceof Player)
                .then(player((ctx, b) -> {
                    for (Player o : Bukkit.getOnlinePlayers()) {
                        if (o != ctx.getSource().getExecutor() && o.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
                    }
                    return b.buildFuture();
                }, this::block))
                .build();
        LiteralCommandNode<CommandSourceStack> unblock = Commands.literal("unblock")
                .requires(src -> src.getExecutor() instanceof Player)
                .then(player((ctx, b) -> b.buildFuture(), this::unblock))
                .build();
        return List.of(friend, block, unblock);
    }
}
