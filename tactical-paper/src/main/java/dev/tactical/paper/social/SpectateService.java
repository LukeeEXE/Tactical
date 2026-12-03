package dev.tactical.paper.social;

import dev.tactical.engine.id.MatchId;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.state.MatchState;
import dev.tactical.paper.arena.ArenaService;
import dev.tactical.paper.arena.MatchArena;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.lobby.LobbyService;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.player.PlayerService;
import dev.tactical.paper.player.SessionContext;
import com.destroystokyo.paper.event.player.PlayerStopSpectatingEntityEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Watching a friend's match from the friends menu. The spectator is invisible to everyone in the match, sees it
 * through their friend's eyes (vanilla spectator camera) and only ever through that friend's team: when the friend is
 * dead it switches to an alive teammate of theirs, and with nobody alive it holds still. They cannot fly free, pick
 * other players or teleport. {@code /spectate leave} (or the match ending) brings them back to the lobby.
 */
public final class SpectateService implements Service, Listener {

    private record Watch(MatchId match, UUID friend) {
    }

    private final Plugin plugin;
    private final MatchService matches;
    private final ArenaService arenas;
    private final LobbyService lobby;
    private final PlayerService players;
    private final Map<UUID, Watch> watching = new HashMap<>();
    /** Set while this service changes a spectator's camera (those changes are not cancelled). */
    private boolean moving;
    private BukkitTask task;

    public SpectateService(Plugin plugin, MatchService matches, ArenaService arenas, LobbyService lobby, PlayerService players) {
        this.plugin = plugin;
        this.matches = matches;
        this.arenas = arenas;
        this.lobby = lobby;
        this.players = players;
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
        for (UUID id : List.copyOf(watching.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) stop(p, null);
        }
    }

    /** The friend this player is watching, if any. */
    public Optional<UUID> watching(UUID viewer) {
        Watch w = watching.get(viewer);
        return w == null ? Optional.empty() : Optional.of(w.friend());
    }

    public boolean isSpectating(UUID viewer) {
        return watching.containsKey(viewer);
    }

    /** Starts watching {@code friend}'s match; false (with a message) when that is not possible. */
    public boolean spectate(Player viewer, UUID friend) {
        GameMatch m = matches.matchOf(friend).orElse(null);
        Player f = Bukkit.getPlayer(friend);
        if (m == null || f == null || m.state() == MatchState.POSTGAME) {
            viewer.sendMessage(Component.text("That player is not in a match right now.", NamedTextColor.RED));
            return false;
        }
        if (matches.matchOf(viewer.getUniqueId()).isPresent()) {
            viewer.sendMessage(Component.text("You cannot spectate while you are in a match.", NamedTextColor.RED));
            return false;
        }
        MatchArena arena = arenas.arena(m.id()).orElse(null);
        if (arena == null) {
            viewer.sendMessage(Component.text("That match is still loading, try again in a moment.", NamedTextColor.RED));
            return false;
        }
        if (viewer.getOpenInventory().getTopInventory().getHolder() != null) viewer.closeInventory();
        watching.put(viewer.getUniqueId(), new Watch(m.id(), friend));
        players.session(viewer).enterMatch(m.id(), SessionContext.SPECTATING);
        viewer.getInventory().clear();
        viewer.setGameMode(GameMode.SPECTATOR);
        for (Player o : m.onlinePlayers()) o.hideEntity(plugin, viewer); // nobody in the match sees them
        moving = true;
        try {
            dev.tactical.paper.core.Teleports.to(viewer, f.getLocation());
        } finally {
            moving = false;
        }
        viewer.sendMessage(Component.text("Spectating " + f.getName() + ". ", NamedTextColor.GRAY)
                .append(Component.text("/spectate leave", NamedTextColor.WHITE))
                .append(Component.text(" to return to the lobby.", NamedTextColor.GRAY)));
        Bukkit.getScheduler().runTaskLater(plugin, () -> retarget(viewer), 2L);
        return true;
    }

    /** Stops watching; back to the lobby with a message (null = none). */
    public void stop(Player viewer, String message) {
        Watch w = watching.remove(viewer.getUniqueId());
        if (w == null) return;
        for (Player o : Bukkit.getOnlinePlayers()) o.showEntity(plugin, viewer);
        moving = true;
        try {
            if (viewer.getGameMode() == GameMode.SPECTATOR) viewer.setSpectatorTarget(null);
            players.session(viewer).returnToLobby();
            lobby.sendToLobby(viewer);
        } finally {
            moving = false;
        }
        viewer.sendActionBar(Component.empty());
        if (message != null) viewer.sendMessage(Component.text(message, NamedTextColor.GRAY));
    }

    private void tick() {
        for (UUID id : List.copyOf(watching.keySet())) {
            Player p = Bukkit.getPlayer(id);
            Watch w = watching.get(id);
            if (p == null) {
                watching.remove(id);
                continue;
            }
            if (matches.matchOf(id).isPresent()) { // their own match started: the match took them over
                watching.remove(id);
                for (Player o : Bukkit.getOnlinePlayers()) o.showEntity(plugin, p);
                continue;
            }
            GameMatch m = matches.matches().stream().filter(x -> x.id().equals(w.match())).findFirst().orElse(null);
            if (m == null || m.state() == MatchState.POSTGAME) {
                stop(p, "The match you were watching is over.");
                continue;
            }
            for (Player o : m.onlinePlayers()) if (o.canSee(p)) o.hideEntity(plugin, p); // e.g. reconnected players
            retarget(p);
            p.sendActionBar(status(m, w));
        }
    }

    private Component status(GameMatch m, Watch w) {
        MatchMember friend = m.member(w.friend()).orElse(null);
        var mine = friend == null ? dev.tactical.engine.team.TeamId.A : friend.team();
        int a = m.flow().scoreOf(mine), b = m.flow().scoreOf(mine.other());
        long s = (System.currentTimeMillis() - m.createdAt()) / 1000;
        Player target = Bukkit.getPlayer(w.friend());
        return Component.text()
                .append(Component.text("Spectating ", NamedTextColor.GRAY))
                .append(Component.text(friend == null ? "?" : friend.name(), NamedTextColor.WHITE))
                .append(Component.text("  ", NamedTextColor.GRAY))
                .append(MiniMessage.miniMessage().deserialize(m.rules().displayName()).colorIfAbsent(NamedTextColor.WHITE))
                .append(Component.text("  " + a + " - " + b, a > b ? NamedTextColor.GREEN : a < b ? NamedTextColor.RED : NamedTextColor.WHITE))
                .append(Component.text(String.format("  %d:%02d", s / 60, s % 60), NamedTextColor.GRAY))
                .append(Component.text(target == null ? "  (offline)" : "", NamedTextColor.DARK_GRAY))
                .build();
    }

    /** Watches the friend when alive, else an alive teammate of theirs, else holds still. */
    private void retarget(Player viewer) {
        Watch w = watching.get(viewer.getUniqueId());
        if (w == null) return;
        GameMatch m = matches.matches().stream().filter(x -> x.id().equals(w.match())).findFirst().orElse(null);
        if (m == null) return;
        MatchMember friend = m.member(w.friend()).orElse(null);
        if (friend == null) return;
        Player want = alive(m, w.friend()) ? Bukkit.getPlayer(w.friend()) : null;
        if (want == null) {
            for (MatchMember mm : m.members()) {
                if (mm.team() != friend.team() || mm.virtual() || !alive(m, mm.uuid())) continue;
                want = Bukkit.getPlayer(mm.uuid());
                if (want != null) break;
            }
        }
        Entity current = viewer.getSpectatorTarget();
        if (want == null || (current != null && current.getUniqueId().equals(want.getUniqueId()))) return;
        moving = true;
        try {
            if (!viewer.getWorld().equals(want.getWorld())) dev.tactical.paper.core.Teleports.to(viewer, want.getLocation());
            viewer.setGameMode(GameMode.SPECTATOR);
            viewer.setSpectatorTarget(want);
        } finally {
            moving = false;
        }
    }

    private static boolean alive(GameMatch m, UUID id) {
        return Bukkit.getPlayer(id) != null && m.flow().participant(id).map(Participant::active).orElse(false);
    }

    // ------------------------------------------------------------------ no free camera

    @EventHandler(priority = EventPriority.HIGH)
    public void onStopSpectating(PlayerStopSpectatingEntityEvent e) {
        if (!moving && watching.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        if (moving || !watching.containsKey(e.getPlayer().getUniqueId())) return;
        if (e.getCause() == PlayerTeleportEvent.TeleportCause.SPECTATE) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!watching.containsKey(e.getPlayer().getUniqueId()) || e.getPlayer().getSpectatorTarget() != null) return;
        Location from = e.getFrom(), to = e.getTo();
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            e.setTo(new Location(from.getWorld(), from.getX(), from.getY(), from.getZ(), to.getYaw(), to.getPitch()));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (watching.containsKey(e.getPlayer().getUniqueId())) stop(e.getPlayer(), null);
    }

    public com.mojang.brigadier.tree.LiteralCommandNode<io.papermc.paper.command.brigadier.CommandSourceStack> command(
            java.util.function.BiPredicate<UUID, UUID> friends) {
        return io.papermc.paper.command.brigadier.Commands.literal("spectate")
                .requires(src -> src.getExecutor() instanceof Player)
                .then(io.papermc.paper.command.brigadier.Commands.literal("leave").executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    if (!isSpectating(p.getUniqueId())) {
                        p.sendMessage(Component.text("You are not spectating.", NamedTextColor.RED));
                        return 0;
                    }
                    stop(p, "You stopped spectating.");
                    return 1;
                }))
                .then(io.papermc.paper.command.brigadier.Commands.argument("friend", com.mojang.brigadier.arguments.StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            if (ctx.getSource().getExecutor() instanceof Player self) {
                                for (Player o : Bukkit.getOnlinePlayers()) {
                                    if (friends.test(self.getUniqueId(), o.getUniqueId()) && matches.matchOf(o.getUniqueId()).isPresent()
                                            && o.getName().toLowerCase(java.util.Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
                                }
                            }
                            return b.buildFuture();
                        })
                        .executes(ctx -> {
                            Player p = (Player) ctx.getSource().getExecutor();
                            Player f = Bukkit.getPlayerExact(com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "friend"));
                            if (f == null || !friends.test(p.getUniqueId(), f.getUniqueId())) {
                                p.sendMessage(Component.text("You can only spectate friends who are online.", NamedTextColor.RED));
                                return 0;
                            }
                            if (isSpectating(p.getUniqueId())) stop(p, null);
                            return spectate(p, f.getUniqueId()) ? 1 : 0;
                        }))
                .build();
    }
}
