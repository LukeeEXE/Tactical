package dev.tactical.paper.hud;

import dev.tactical.engine.match.Participant;
import dev.tactical.engine.pack.PackBuilder;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Pings: in a match, the drop key (Q by default) marks the block you are looking at (up to 120 blocks) for your team,
 * unless you hold the bomb (then Q drops it). Dropping is blocked in matches anyway, so Q is free; it needs an item in
 * hand (the client only sends the key then). Most keys (social interactions, tab, advancements, save hotbar) never
 * reach the server. The marker is a text display with the white marker icon, always facing the viewer and drawn
 * through walls, visible only to your teammates (and you); every teammate hears a short ping. One ping per
 * player at a time (a new one replaces it); it lasts 4 s.
 */
public final class PingService implements Service, Listener {

    private static final Key FONT = Key.key("tactical", "ping");
    private static final double RANGE = 120;
    private static final long LIFETIME = 80, COOLDOWN = 10;

    private final Plugin plugin;
    private final MatchService matches;
    private final Map<UUID, Ping> pings = new HashMap<>();
    private final Map<UUID, Long> lastPing = new HashMap<>();
    private BukkitTask task;
    private long now;

    private record Ping(TextDisplay marker, long expires) {
    }

    private static volatile PingService instance;

    /** Where the live pings of {@code team} in this match are (for the minimap). Main thread. */
    public static java.util.List<Location> pings(dev.tactical.paper.match.GameMatch match, dev.tactical.engine.team.TeamId team) {
        PingService s = instance;
        if (s == null) return java.util.List.of();
        java.util.List<Location> out = new java.util.ArrayList<>();
        for (Map.Entry<UUID, Ping> e : s.pings.entrySet()) {
            if (!e.getValue().marker().isValid()) continue;
            if (match.member(e.getKey()).map(MatchMember::team).orElse(null) == team) out.add(e.getValue().marker().getLocation());
        }
        return out;
    }

    /** The arena's item id key: the bomb carries "bomb". */
    private final org.bukkit.NamespacedKey bombKey;

    public PingService(Plugin plugin, MatchService matches) {
        this.plugin = plugin;
        this.matches = matches;
        this.bombKey = new org.bukkit.NamespacedKey(plugin, "item_id");
    }

    @Override
    public void enable() {
        instance = this;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        for (Ping p : pings.values()) if (p.marker().isValid()) p.marker().remove();
        pings.clear();
    }

    /** Runs after the arena cancelled the drop (items never leave a participant); the bomb keeps its own Q. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDrop(PlayerDropItemEvent e) {
        Player p = e.getPlayer();
        GameMatch match = matches.matchOf(p.getUniqueId()).orElse(null);
        MatchMember me = match == null ? null : match.member(p.getUniqueId()).orElse(null);
        if (me == null) return;
        String id = e.getItemDrop().getItemStack().getPersistentDataContainer()
                .get(bombKey, org.bukkit.persistence.PersistentDataType.STRING);
        if ("bomb".equals(id)) return;
        // a drop out of an open menu (shop, kit selection, ...) is not a ping
        if (p.getOpenInventory().getType() != org.bukkit.event.inventory.InventoryType.CRAFTING) return;
        if (!match.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false)) return;
        if (now - lastPing.getOrDefault(p.getUniqueId(), -COOLDOWN) < COOLDOWN) return;
        RayTraceResult hit = p.getWorld().rayTraceBlocks(p.getEyeLocation(), p.getEyeLocation().getDirection(), RANGE,
                FluidCollisionMode.NEVER, true);
        if (hit == null) return;
        lastPing.put(p.getUniqueId(), now);
        Vector out = hit.getHitBlockFace() != null ? hit.getHitBlockFace().getDirection().multiply(0.4) : new Vector(0, 0.4, 0);
        Location at = hit.getHitPosition().add(out).toLocation(p.getWorld());
        Ping old = pings.remove(p.getUniqueId());
        if (old != null && old.marker().isValid()) old.marker().remove();
        TextDisplay marker = p.getWorld().spawn(at, TextDisplay.class, t -> {
            t.text(Component.text(String.valueOf(PackBuilder.PING_MARKER)).font(FONT).color(net.kyori.adventure.text.format.NamedTextColor.WHITE));
            t.setBillboard(Display.Billboard.CENTER);
            t.setSeeThrough(true);
            t.setShadowed(false);
            t.setDefaultBackground(false);
            t.setBackgroundColor(Color.fromARGB(0));
            t.setBrightness(new Display.Brightness(15, 15));
            t.setPersistent(false);
            t.setVisibleByDefault(false);
            t.setTransformation(new Transformation(new Vector3f(0, -0.3f, 0), new AxisAngle4f(), new Vector3f(0.92f), new AxisAngle4f()));
        });
        pings.put(p.getUniqueId(), new Ping(marker, now + LIFETIME));
        for (MatchMember m : match.members()) {
            if (m.team() != me.team()) continue;
            Player t = Bukkit.getPlayer(m.uuid());
            if (t == null || !t.getWorld().equals(p.getWorld())) continue;
            t.showEntity(plugin, marker);
            // played on each teammate (not at the marker), so the whole team hears that someone pinged
            t.playSound(t, Sound.BLOCK_NOTE_BLOCK_BELL, SoundCategory.PLAYERS, 0.8f, 1.8f);
        }
    }

    private void tick() {
        now++;
        Iterator<Map.Entry<UUID, Ping>> it = pings.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Ping> e = it.next();
            Ping p = e.getValue();
            if (now >= p.expires() || !p.marker().isValid() || matches.matchOf(e.getKey()).isEmpty()) {
                if (p.marker().isValid()) p.marker().remove();
                it.remove();
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Ping p = pings.remove(e.getPlayer().getUniqueId());
        if (p != null && p.marker().isValid()) p.marker().remove();
        lastPing.remove(e.getPlayer().getUniqueId());
    }
}
