package dev.tactical.paper.social;

import dev.tactical.paper.core.Service;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Who is away (shown to friends). A player is AFK when they have not moved or looked around in the lobby for
 * {@link #LOBBY_AFK_MILLIS} (chatting and commands count as activity too), or after being taken out of a queue for being AFK; any movement clears it. Players in a
 * match are never shown as AFK here (in-match AFK is the match's own rule).
 */
public final class AfkService implements Service, Listener {

    public static final long LOBBY_AFK_MILLIS = 30 * 60_000L;
    /** Queued players who do not move for this long are taken out of the queue (and marked AFK). */
    public static final long QUEUE_AFK_MILLIS = 5 * 60_000L;

    private final Plugin plugin;
    private final Predicate<UUID> inMatch;
    private final Map<UUID, Long> lastActive = new ConcurrentHashMap<>();
    private final Set<UUID> flagged = ConcurrentHashMap.newKeySet();

    public AfkService(Plugin plugin, Predicate<UUID> inMatch) {
        this.plugin = plugin;
        this.inMatch = inMatch;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) lastActive.put(p.getUniqueId(), now);
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
    }

    /** Milliseconds since the player last moved or looked around (0 if unknown). */
    public long idleMillis(UUID id) {
        Long t = lastActive.get(id);
        return t == null ? 0 : System.currentTimeMillis() - t;
    }

    public boolean isAfk(UUID id) {
        if (Bukkit.getPlayer(id) == null || inMatch.test(id)) return false;
        return flagged.contains(id) || idleMillis(id) >= LOBBY_AFK_MILLIS;
    }

    /** Marks the player AFK until they next move (e.g. taken out of a queue for being AFK). */
    public void markAfk(UUID id) {
        flagged.add(id);
    }

    /** Counts as activity now (e.g. the player just queued). */
    public void touch(UUID id) {
        lastActive.put(id, System.currentTimeMillis());
        flagged.remove(id);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(io.papermc.paper.event.player.AsyncChatEvent e) {
        touch(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(org.bukkit.event.player.PlayerCommandPreprocessEvent e) {
        touch(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        lastActive.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        lastActive.remove(e.getPlayer().getUniqueId());
        flagged.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Location a = e.getFrom(), b = e.getTo();
        boolean moved = a.getX() != b.getX() || a.getY() != b.getY() || a.getZ() != b.getZ()
                || a.getYaw() != b.getYaw() || a.getPitch() != b.getPitch();
        if (!moved) return;
        lastActive.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
        flagged.remove(e.getPlayer().getUniqueId());
    }
}
