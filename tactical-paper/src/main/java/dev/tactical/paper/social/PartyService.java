package dev.tactical.paper.social;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.gui.MenuService;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.queue.QueueService;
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
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Parties ({@code /party}, the party menu): up to {@link #MAX} players, the leader first. The leader invites (chat
 * message with ACCEPT / REJECT, 60 s; invites from ignored players never arrive), kicks, disbands, queues the whole
 * party together (one group: always the same team) and can ask everyone to teleport to them. Leaving or logging out
 * passes the lead to the next member; a party of one ends. Any change while queued takes the party out of the queue.
 */
public final class PartyService implements Service, Listener {

    public static final int MAX = 5;
    public static final long INVITE_MILLIS = 60_000L, TELEPORT_MILLIS = 60_000L;
    public static final Key CLICK = Key.key("tactical", "party");

    /** A party; {@code members} in join order, the leader first. */
    public static final class Party {
        final UUID id = UUID.randomUUID();
        final List<UUID> members = new ArrayList<>();
        final Map<UUID, Long> invites = new HashMap<>();
        final Map<UUID, Long> teleports = new HashMap<>();

        public UUID leader() {
            return members.getFirst();
        }

        public List<UUID> members() {
            return List.copyOf(members);
        }

        public Map<UUID, Long> invites() {
            return Map.copyOf(invites);
        }
    }

    private final Plugin plugin;
    private final MatchService matches;
    private final QueueService queue;
    private final IgnoreService ignores;
    private final MenuService menus;
    private final Map<UUID, Party> byPlayer = new HashMap<>();
    private final Map<UUID, Party> byId = new HashMap<>();
    private FriendService friends;
    private SpectateService spectate;
    private BukkitTask task;

    public PartyService(Plugin plugin, MatchService matches, QueueService queue, IgnoreService ignores, MenuService menus) {
        this.plugin = plugin;
        this.matches = matches;
        this.queue = queue;
        this.ignores = ignores;
        this.menus = menus;
    }

    public void wire(FriendService friends, SpectateService spectate) {
        this.friends = friends;
        this.spectate = spectate;
        friends.setPartyInvite((p, id) -> invite(p, id));
        queue.setGroups(this::queueGroup);
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
    }

    public Optional<Party> partyOf(UUID player) {
        return Optional.ofNullable(byPlayer.get(player));
    }

    public boolean isLeader(UUID player) {
        Party p = byPlayer.get(player);
        return p != null && p.leader().equals(player);
    }

    /**
     * Who queues when {@code p} presses PLAY: the party (online members) when they lead it, a refusal message when a
     * member tries, or just {@code p} without a party.
     */
    private QueueService.Group queueGroup(Player p) {
        Party party = byPlayer.get(p.getUniqueId());
        if (party == null) return new QueueService.Group(List.of(p), null);
        if (!party.leader().equals(p.getUniqueId())) return new QueueService.Group(List.of(), "Only your party leader can queue.");
        List<Player> online = new ArrayList<>();
        for (UUID id : party.members) {
            Player o = Bukkit.getPlayer(id);
            if (o != null) online.add(o);
        }
        return new QueueService.Group(online, null);
    }

    private void tick() {
        long now = System.currentTimeMillis();
        for (Party p : byId.values()) {
            p.invites.values().removeIf(t -> t < now);
            p.teleports.values().removeIf(t -> t < now);
        }
        for (Party p : List.copyOf(byId.values())) if (p.members.size() <= 1 && p.invites.isEmpty()) end(p, null); // nobody joined
        menus.refreshWhere(m -> m instanceof PartyMenu);
    }

    // ------------------------------------------------------------------ messages

    private static void fail(Player p, String message) {
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_WARNING_RED, NamedTextColor.RED, Component.text(message, NamedTextColor.RED)));
    }

    private static Component info(String text) {
        return ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.AQUA, Component.text(text, NamedTextColor.GRAY));
    }

    private void broadcast(Party party, Component line) {
        for (UUID id : party.members) {
            Player o = Bukkit.getPlayer(id);
            if (o != null) o.sendMessage(line);
        }
    }

    private static Component button(char glyph, String action, String hover, NamedTextColor color) {
        return ChatStyle.icon(glyph)
                .clickEvent(ClickEvent.custom(CLICK, BinaryTagHolder.binaryTagHolder("\"" + action + "\"")))
                .hoverEvent(HoverEvent.showText(Component.text(hover, color)));
    }

    /** The party changed: it leaves the queue (it has to queue again as it is now). */
    private void changed(Party party) {
        for (UUID id : party.members) {
            if (queue.entryOf(id).isPresent()) {
                queue.cancel(id, "Your party changed, so it left the queue.");
                break;
            }
        }
        menus.refreshWhere(m -> m instanceof PartyMenu);
    }

    // ------------------------------------------------------------------ actions

    /** Invites {@code target} (creates the party with {@code from} as leader when needed). */
    public void invite(Player from, UUID target) {
        Player t = Bukkit.getPlayer(target);
        if (t == null) {
            fail(from, "That player is not online.");
            return;
        }
        if (target.equals(from.getUniqueId())) {
            fail(from, "You cannot invite yourself.");
            return;
        }
        Party party = byPlayer.get(from.getUniqueId());
        if (party != null && !party.leader().equals(from.getUniqueId())) {
            fail(from, "Only your party leader can invite players.");
            return;
        }
        if (party != null && party.members.contains(target)) {
            fail(from, t.getName() + " is already in your party.");
            return;
        }
        if (byPlayer.containsKey(target)) {
            fail(from, t.getName() + " is already in a party.");
            return;
        }
        if (party != null && party.members.size() >= MAX) {
            fail(from, "Your party is full (" + MAX + " players).");
            return;
        }
        if (party != null && party.invites.containsKey(target)) {
            fail(from, "You already invited " + t.getName() + ".");
            return;
        }
        if (party == null) {
            party = new Party();
            party.members.add(from.getUniqueId());
            byPlayer.put(from.getUniqueId(), party);
            byId.put(party.id, party);
        }
        party.invites.put(target, System.currentTimeMillis() + INVITE_MILLIS);
        from.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN,
                Component.text("Party invite sent to " + t.getName() + ". It expires in 60 seconds.", NamedTextColor.GRAY)));
        menus.refreshWhere(m -> m instanceof PartyMenu);
        if (ignores.ignores(target, from.getUniqueId())) return; // they ignore you: it never reaches them
        t.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.AQUA, Component.text()
                .append(FriendService.name(from.getUniqueId(), from.getName(), NamedTextColor.WHITE))
                .append(Component.text(" invited you to their party.", NamedTextColor.GRAY)).build()));
        t.sendMessage(Component.text()
                .append(button(HudGlyphs.CHAT_ACCEPT, "accept " + party.id, "Join " + from.getName() + "'s party", NamedTextColor.GREEN))
                .append(Component.text(" "))
                .append(button(HudGlyphs.CHAT_REJECT, "deny " + party.id, "Reject the invite", NamedTextColor.RED))
                .build());
        t.playSound(t, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 1.2f);
    }

    private void accept(Player p, UUID partyId) {
        Party party = byId.get(partyId);
        Long until = party == null ? null : party.invites.get(p.getUniqueId());
        if (until == null || until < System.currentTimeMillis()) {
            fail(p, "That party invite is no longer valid.");
            return;
        }
        if (byPlayer.containsKey(p.getUniqueId())) {
            fail(p, "Leave your current party first (/party leave).");
            return;
        }
        if (party.members.size() >= MAX) {
            fail(p, "That party is full.");
            return;
        }
        party.invites.remove(p.getUniqueId());
        if (queue.entryOf(p.getUniqueId()).isPresent()) queue.cancel(p.getUniqueId(), "You joined a party, so you left the queue.");
        party.members.add(p.getUniqueId());
        byPlayer.put(p.getUniqueId(), party);
        broadcast(party, ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN, Component.text()
                .append(FriendService.name(p.getUniqueId(), p.getName(), NamedTextColor.WHITE))
                .append(Component.text(" joined the party.", NamedTextColor.GREEN)).build()));
        changed(party);
    }

    private void deny(Player p, UUID partyId) {
        Party party = byId.get(partyId);
        if (party == null || party.invites.remove(p.getUniqueId()) == null) {
            fail(p, "That party invite is no longer valid.");
            return;
        }
        p.sendMessage(info("Party invite rejected."));
        if (party.members.size() == 1 && party.invites.isEmpty()) end(party, null); // nobody else was ever in it
    }

    /** Leaves (or, as the last member, ends) the party. */
    public void leave(Player p) {
        Party party = byPlayer.get(p.getUniqueId());
        if (party == null) {
            fail(p, "You are not in a party.");
            return;
        }
        remove(party, p.getUniqueId(), p.getName() + " left the party.");
        p.sendMessage(info("You left the party."));
    }

    private void remove(Party party, UUID who, String announce) {
        boolean wasLeader = party.leader().equals(who);
        changed(party);
        party.members.remove(who);
        byPlayer.remove(who);
        party.teleports.remove(who);
        if (party.members.size() <= 1) {
            end(party, party.members.isEmpty() ? null : "The party ended: everyone else left.");
            return;
        }
        broadcast(party, info(announce));
        if (wasLeader) {
            Player lead = Bukkit.getPlayer(party.leader());
            broadcast(party, info((lead == null ? "Someone" : lead.getName()) + " now leads the party."));
        }
        menus.refreshWhere(m -> m instanceof PartyMenu);
    }

    private void end(Party party, String message) {
        if (message != null) broadcast(party, info(message));
        for (UUID id : party.members) byPlayer.remove(id);
        party.members.clear();
        byId.remove(party.id);
        menus.refreshWhere(m -> m instanceof PartyMenu);
    }

    public void kick(Player leader, UUID target) {
        Party party = byPlayer.get(leader.getUniqueId());
        if (party == null || !party.leader().equals(leader.getUniqueId())) {
            fail(leader, "Only the party leader can kick players.");
            return;
        }
        if (target.equals(leader.getUniqueId()) || !party.members.contains(target)) return;
        Player t = Bukkit.getPlayer(target);
        String name = t != null ? t.getName() : "A player";
        if (t != null) t.sendMessage(info("You were kicked from the party."));
        remove(party, target, name + " was kicked from the party.");
    }

    public void disband(Player leader) {
        Party party = byPlayer.get(leader.getUniqueId());
        if (party == null || !party.leader().equals(leader.getUniqueId())) {
            fail(leader, "Only the party leader can disband the party.");
            return;
        }
        changed(party);
        end(party, leader.getName() + " disbanded the party.");
    }

    /** Asks every member in the lobby to teleport to the leader. */
    public void teleportRequest(Player leader) {
        Party party = byPlayer.get(leader.getUniqueId());
        if (party == null || !party.leader().equals(leader.getUniqueId())) {
            fail(leader, "Only the party leader can do that.");
            return;
        }
        if (!inLobby(leader)) {
            fail(leader, "You can only do that in the lobby.");
            return;
        }
        int sent = 0;
        for (UUID id : party.members) {
            Player m = Bukkit.getPlayer(id);
            if (m == null || m == leader || !inLobby(m)) continue;
            party.teleports.put(id, System.currentTimeMillis() + TELEPORT_MILLIS);
            m.sendMessage(ChatStyle.line(HudGlyphs.CHAT_PLAYER, NamedTextColor.AQUA, Component.text()
                    .append(Component.text(leader.getName(), NamedTextColor.WHITE))
                    .append(Component.text(" wants you to teleport to them.", NamedTextColor.GRAY)).build()));
            m.sendMessage(button(HudGlyphs.CHAT_ACCEPT, "teleport " + party.id, "Teleport to " + leader.getName(), NamedTextColor.GREEN));
            sent++;
        }
        leader.sendMessage(sent == 0 ? info("Nobody in your party is in the lobby.")
                : info("Teleport request sent to " + sent + (sent == 1 ? " player." : " players.")));
    }

    private void acceptTeleport(Player p, UUID partyId) {
        Party party = byId.get(partyId);
        Long until = party == null ? null : party.teleports.remove(p.getUniqueId());
        Player leader = party == null ? null : Bukkit.getPlayer(party.leader());
        if (until == null || until < System.currentTimeMillis() || leader == null || !party.members.contains(p.getUniqueId())) {
            fail(p, "That teleport request is no longer valid.");
            return;
        }
        if (!inLobby(p) || !inLobby(leader)) {
            fail(p, "You can only teleport in the lobby.");
            return;
        }
        dev.tactical.paper.core.Teleports.to(p, leader.getLocation());
        p.playSound(p, Sound.ENTITY_ENDERMAN_TELEPORT, 0.6f, 1.2f);
    }

    private boolean inLobby(Player p) {
        return matches.matchOf(p.getUniqueId()).isEmpty() && (spectate == null || !spectate.isSpectating(p.getUniqueId()));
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
        UUID id;
        try {
            id = UUID.fromString(parts[1]);
        } catch (IllegalArgumentException ex) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            switch (parts[0]) {
                case "accept" -> accept(p, id);
                case "deny" -> deny(p, id);
                case "teleport" -> acceptTeleport(p, id);
                default -> { }
            }
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Party party = byPlayer.get(e.getPlayer().getUniqueId());
        if (party != null) remove(party, e.getPlayer().getUniqueId(), e.getPlayer().getName() + " logged out and left the party.");
        for (Party p : byId.values()) p.invites.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ menu and commands

    public void openMenu(Player p) {
        FriendsMenu.Context ctx = friends == null ? null : friends.menuContext();
        if (ctx == null) return;
        menus.open(p, new PartyMenu(this, friends, ctx, p.getUniqueId()));
    }

    private Optional<UUID> inviteFrom(Player p, String name) {
        for (Party party : byId.values()) {
            if (!party.invites.containsKey(p.getUniqueId())) continue;
            Player lead = Bukkit.getPlayer(party.leader());
            if (lead != null && lead.getName().equalsIgnoreCase(name)) return Optional.of(party.id);
        }
        return Optional.empty();
    }

    private static com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, String> player(
            com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> s, BiConsumer<Player, String> action) {
        return Commands.argument("player", StringArgumentType.word()).suggests(s).executes(ctx -> {
            action.accept((Player) ctx.getSource().getExecutor(), StringArgumentType.getString(ctx, "player"));
            return 1;
        });
    }

    private com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> online() {
        return (ctx, b) -> {
            for (Player o : Bukkit.getOnlinePlayers()) {
                if (o != ctx.getSource().getExecutor() && o.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
            }
            return b.buildFuture();
        };
    }

    private com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> members() {
        return (ctx, b) -> {
            if (ctx.getSource().getExecutor() instanceof Player self && byPlayer.containsKey(self.getUniqueId())) {
                for (UUID id : byPlayer.get(self.getUniqueId()).members) {
                    Player o = Bukkit.getPlayer(id);
                    if (o != null && o != self && o.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
                }
            }
            return b.buildFuture();
        };
    }

    /** {@code /party [invite|accept|deny|leave|kick|disband|teleport]} (alias {@code /p}). */
    public LiteralCommandNode<CommandSourceStack> command() {
        return Commands.literal("party")
                .requires(src -> src.getExecutor() instanceof Player)
                .executes(ctx -> {
                    openMenu((Player) ctx.getSource().getExecutor());
                    return 1;
                })
                .then(Commands.literal("invite").then(player(online(), (p, n) -> {
                    Player t = Bukkit.getPlayerExact(n);
                    if (t == null) fail(p, n + " is not online.");
                    else invite(p, t.getUniqueId());
                })))
                .then(Commands.literal("accept").then(player(online(), (p, n) -> inviteFrom(p, n)
                        .ifPresentOrElse(id -> accept(p, id), () -> fail(p, "You have no party invite from " + n + ".")))))
                .then(Commands.literal("deny").then(player(online(), (p, n) -> inviteFrom(p, n)
                        .ifPresentOrElse(id -> deny(p, id), () -> fail(p, "You have no party invite from " + n + ".")))))
                .then(Commands.literal("leave").executes(ctx -> {
                    leave((Player) ctx.getSource().getExecutor());
                    return 1;
                }))
                .then(Commands.literal("kick").then(player(members(), (p, n) -> {
                    Player t = Bukkit.getPlayerExact(n);
                    if (t == null) fail(p, n + " is not online.");
                    else kick(p, t.getUniqueId());
                })))
                .then(Commands.literal("disband").executes(ctx -> {
                    disband((Player) ctx.getSource().getExecutor());
                    return 1;
                }))
                .then(Commands.literal("teleport").executes(ctx -> {
                    teleportRequest((Player) ctx.getSource().getExecutor());
                    return 1;
                }))
                .build();
    }
}
