package dev.tactical.paper.item;

import dev.tactical.engine.match.Participant;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * State of the custom effects in {@link TimedEffect}: what each player has and until when, plus the listeners and the
 * per-tick work they need. Effects end early when the player dies, leaves, is cleansed or the round is over.
 */
public final class TimedEffects implements Listener {

    private static TimedEffects instance;

    /** Opponents within this many blocks glow for a seeking player. */
    static final double SEEK_RADIUS = 15;
    /** Seeking: each pulse lasts this long, the second one starts this long after the first. */
    static final int SEEK_PULSE_TICKS = 20, SEEK_SECOND_PULSE = 100;
    static final double VULNERABILITY = 1.25, WEAKNESS_DAMAGE = 0.75, WEAKNESS_MINING = -0.75;
    static final String RING_SOUND = "effect.suppression";

    private final Plugin plugin;
    private final MatchService matches;
    private final NamespacedKey miningKey;
    private final Map<UUID, EnumMap<TimedEffect.Kind, Long>> until = new HashMap<>();
    private final Map<UUID, Location> recallAnchor = new HashMap<>();
    private final Map<UUID, Integer> recallTotal = new HashMap<>();
    /** Seeking: the ticks each player's next pulses fire at. */
    private final Map<UUID, List<Long>> seekPulses = new HashMap<>();
    /** viewer -> (target -> tick the glow ends). Read by the smoke veil on the main thread. */
    private final Map<UUID, Map<UUID, Long>> revealed = new HashMap<>();
    /** Suppressed players (read on network threads). */
    private static final Set<UUID> SUPPRESSED = ConcurrentHashMap.newKeySet();
    private final BukkitTask task;

    TimedEffects(Plugin plugin, MatchService matches) {
        this.plugin = plugin;
        this.matches = matches;
        this.miningKey = new NamespacedKey(plugin, "weakness_mining");
        instance = this;
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    static TimedEffects get() {
        return instance;
    }

    private static long now() {
        return Bukkit.getCurrentTick();
    }

    // ------------------------------------------------------------------ queries

    private boolean has(UUID p, TimedEffect.Kind k) {
        EnumMap<TimedEffect.Kind, Long> m = until.get(p);
        Long u = m == null ? null : m.get(k);
        return u != null && u > now();
    }

    /** Whether the player may not use utility right now (constraining). */
    public static boolean constrained(Player p) {
        TimedEffects t = instance;
        return t != null && t.has(p.getUniqueId(), TimedEffect.Kind.CONSTRAINING);
    }

    /** Tells a constrained player why nothing happened. */
    public static boolean denyConstrained(Player p) {
        if (!constrained(p)) return false;
        dev.tactical.paper.hud.ActionBars.status(p, Component.text("Your utility is disabled", NamedTextColor.RED), 20);
        return true;
    }

    /** Whether {@code target} glows for {@code viewer} (seeking). */
    public static boolean reveals(UUID viewer, UUID target) {
        TimedEffects t = instance;
        if (t == null) return false;
        Map<UUID, Long> m = t.revealed.get(viewer);
        Long end = m == null ? null : m.get(target);
        return end != null && end > now();
    }

    /** Whether the player hears nothing but the ringing (network threads). */
    static boolean suppressed(UUID player) {
        return SUPPRESSED.contains(player);
    }

    // ------------------------------------------------------------------ applying

    void apply(TimedEffect.Kind kind, Player target, Player source, int ticks) {
        UUID id = target.getUniqueId();
        if (kind != TimedEffect.Kind.SUPPRESSION) CustomEffects.playEffectSound(target, kind.id()); // suppression: its own ring
        switch (kind) {
            case WEAVING -> {
                weave(target);
                return;
            }
            case SEEKING -> {
                seekPulses.put(id, new ArrayList<>(List.of(now(), now() + SEEK_SECOND_PULSE)));
                return;
            }
            case RECALLING -> {
                if (!has(id, kind)) recallAnchor.put(id, target.getLocation().clone()); // a second recall keeps the first spot
                recallTotal.put(id, ticks);
            }
            case SUPPRESSION -> {
                target.stopAllSounds();
                target.stopSound(net.kyori.adventure.sound.SoundStop.named(net.kyori.adventure.key.Key.key("tactical", RING_SOUND)));
                SUPPRESSED.add(id);
                target.playSound(net.kyori.adventure.sound.Sound.sound(net.kyori.adventure.key.Key.key("tactical", RING_SOUND),
                        net.kyori.adventure.sound.Sound.Source.VOICE, 0.7f, 1f)); // VOICE: let through by the mute
            }
            case WEAKNESS -> {
                AttributeInstance mine = target.getAttribute(Attribute.BLOCK_BREAK_SPEED);
                if (mine != null && mine.getModifier(miningKey) == null) {
                    mine.addTransientModifier(new AttributeModifier(miningKey, WEAKNESS_MINING,
                            AttributeModifier.Operation.MULTIPLY_SCALAR_1));
                }
            }
            default -> { }
        }
        EnumMap<TimedEffect.Kind, Long> m = until.computeIfAbsent(id, k -> new EnumMap<>(TimedEffect.Kind.class));
        m.merge(kind, now() + ticks, Math::max);
    }

    /** 2-3 cobwebs in free spots of the 3x3 area at the player's feet (journaled: removed at round reset). */
    private void weave(Player p) {
        Block feet = p.getLocation().getBlock();
        List<Block> free = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Block b = feet.getRelative(dx, 0, dz);
                if (b.getType().isAir()) free.add(b);
            }
        }
        java.util.Collections.shuffle(free);
        int n = Math.min(free.size(), 2 + ThreadLocalRandom.current().nextInt(2));
        org.bukkit.block.data.BlockData web = Material.COBWEB.createBlockData();
        for (int i = 0; i < n; i++) {
            Block b = free.get(i);
            if (CustomEffects.placeBlock(b, web)) {
                b.getWorld().spawnParticle(org.bukkit.Particle.BLOCK, b.getLocation().add(0.5, 0.5, 0.5), 12, 0.3, 0.3, 0.3, web);
            }
        }
        p.getWorld().playSound(p.getLocation(), org.bukkit.Sound.BLOCK_WOOL_PLACE, 1f, 0.8f);
    }

    // ------------------------------------------------------------------ ending

    /** Ends every effect on the player (cleanse, death, round over). */
    public void clear(Player p) {
        UUID id = p.getUniqueId();
        EnumMap<TimedEffect.Kind, Long> m = until.remove(id);
        if (m != null) for (TimedEffect.Kind k : m.keySet()) end(p, k, false);
        seekPulses.remove(id);
        revealed.remove(id);
    }

    public static void clearAll(Player p) {
        TimedEffects t = instance;
        if (t != null) t.clear(p);
    }

    private void end(Player p, TimedEffect.Kind k, boolean expired) {
        UUID id = p.getUniqueId();
        switch (k) {
            case RECALLING -> {
                Location back = recallAnchor.remove(id);
                recallTotal.remove(id);
                p.sendExperienceChange(p.getExp(), p.getLevel()); // the real XP bar again
                if (expired && back != null && back.getWorld().equals(p.getWorld()) && alive(p)) {
                    p.getWorld().playSound(p.getLocation(), org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1f);
                    back.setYaw(p.getLocation().getYaw());
                    back.setPitch(p.getLocation().getPitch());
                    p.teleport(back);
                    p.getWorld().playSound(back, org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1.2f);
                }
            }
            case SUPPRESSION -> {
                SUPPRESSED.remove(id);
                p.stopSound(net.kyori.adventure.sound.SoundStop.named(net.kyori.adventure.key.Key.key("tactical", RING_SOUND)));
            }
            case WEAKNESS -> {
                AttributeInstance mine = p.getAttribute(Attribute.BLOCK_BREAK_SPEED);
                if (mine != null) mine.removeModifier(miningKey);
            }
            default -> { }
        }
    }

    private boolean alive(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        return m != null && m.state().isRoundActive() && !m.flow().isPaused()
                && m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false);
    }

    // ------------------------------------------------------------------ tick

    private void tick() {
        long now = now();
        for (UUID id : new ArrayList<>(until.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) {
                until.remove(id);
                SUPPRESSED.remove(id);
                continue;
            }
            if (!alive(p)) {
                clear(p);
                continue;
            }
            EnumMap<TimedEffect.Kind, Long> m = until.get(id);
            for (TimedEffect.Kind k : new ArrayList<>(m.keySet())) {
                long u = m.get(k);
                if (u <= now) {
                    m.remove(k);
                    end(p, k, true);
                } else if (k == TimedEffect.Kind.RECALLING) {
                    int total = Math.max(1, recallTotal.getOrDefault(id, 200));
                    float left = (u - now) / (float) total;
                    p.sendExperienceChange(Math.max(0f, Math.min(1f, left)), (int) Math.ceil((u - now) / 20.0)); // countdown
                }
            }
            if (m.isEmpty()) until.remove(id);
        }
        // seeking pulses
        for (UUID id : new ArrayList<>(seekPulses.keySet())) {
            Player p = Bukkit.getPlayer(id);
            List<Long> pulses = seekPulses.get(id);
            if (p == null || !alive(p)) {
                seekPulses.remove(id);
                revealed.remove(id);
                continue;
            }
            if (!pulses.isEmpty() && pulses.get(0) <= now) {
                pulses.remove(0);
                pulse(p);
            }
            if (pulses.isEmpty() && !revealed.containsKey(id)) seekPulses.remove(id);
        }
        revealed.values().removeIf(m -> {
            m.values().removeIf(end -> end <= now);
            return m.isEmpty();
        });
    }

    /** One seeking pulse: every living opponent within 15 blocks glows for this player for a second. */
    private void pulse(Player viewer) {
        GameMatch m = matches.matchOf(viewer.getUniqueId()).orElse(null);
        MatchMember me = m == null ? null : m.member(viewer.getUniqueId()).orElse(null);
        if (me == null) return;
        Map<UUID, Long> shown = revealed.computeIfAbsent(viewer.getUniqueId(), k -> new HashMap<>());
        for (MatchMember mm : m.members()) {
            if (mm.team() == me.team()) continue;
            Player t = Bukkit.getPlayer(mm.uuid());
            if (t == null || !t.getWorld().equals(viewer.getWorld())) continue;
            if (!m.flow().participant(mm.uuid()).map(Participant::active).orElse(false)) continue;
            if (t.getLocation().distanceSquared(viewer.getLocation()) > SEEK_RADIUS * SEEK_RADIUS) continue;
            shown.put(t.getUniqueId(), now() + SEEK_PULSE_TICKS);
        }
        viewer.playSound(viewer.getLocation(), org.bukkit.Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 0.8f, 1.6f);
    }

    // ------------------------------------------------------------------ listeners

    /** Vulnerability (hits taken +25%) and weakness (hits dealt -25%), for damage from players. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;
        Player attacker = dev.tactical.paper.arena.KillMethods.attacker(e);
        if (attacker == null || attacker.equals(victim)) return;
        double f = 1;
        if (has(victim.getUniqueId(), TimedEffect.Kind.VULNERABILITY)) f *= VULNERABILITY;
        if (has(attacker.getUniqueId(), TimedEffect.Kind.WEAKNESS)) f *= WEAKNESS_DAMAGE;
        if (f != 1) e.setDamage(e.getDamage() * f);
    }

    /** Constraining: no utility (custom items, potions, cobwebs, TNT, construction blocks, golden apples). */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onUseUtility(org.bukkit.event.player.PlayerInteractEvent e) {
        if (!constrained(e.getPlayer()) || !isUtility(e.getItem())) return;
        e.setCancelled(true);
        e.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        denyConstrained(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onConsume(org.bukkit.event.player.PlayerItemConsumeEvent e) {
        if (constrained(e.getPlayer()) && isUtility(e.getItem())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlace(org.bukkit.event.block.BlockPlaceEvent e) {
        if (constrained(e.getPlayer()) && isUtility(e.getItemInHand())) {
            e.setCancelled(true);
            denyConstrained(e.getPlayer());
        }
    }

    private static boolean isUtility(ItemStack it) {
        if (it == null || it.getType().isAir()) return false;
        Material m = it.getType();
        ItemCategory c = ItemCategory.of(m);
        if (c == ItemCategory.WEAPON || c == ItemCategory.ARMOR || c == ItemCategory.AMMO) return false;
        return m == Material.COBWEB || m == Material.TNT || m == Material.INFESTED_STONE || m == Material.GOLDEN_APPLE
                || m == Material.ENCHANTED_GOLDEN_APPLE || m == Material.POTION || m == Material.SPLASH_POTION
                || m == Material.LINGERING_POTION || (it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer()
                        .has(new NamespacedKey("tactical", "item_id")));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        clear(e.getPlayer());
        SUPPRESSED.remove(e.getPlayer().getUniqueId());
    }

    void shutdown() {
        task.cancel();
        for (UUID id : new ArrayList<>(until.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) clear(p);
        }
        until.clear();
        SUPPRESSED.clear();
        instance = null;
    }

    /** For the effects' colour / description helpers: the kinds every effect type id maps to. */
    static Set<String> ids() {
        Set<String> s = new HashSet<>();
        for (TimedEffect.Kind k : TimedEffect.Kind.values()) s.add(k.id());
        return s;
    }
}
