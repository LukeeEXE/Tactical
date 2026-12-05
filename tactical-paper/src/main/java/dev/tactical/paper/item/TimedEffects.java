package dev.tactical.paper.item;

import dev.tactical.engine.match.MatchFlowEvent;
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
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * State of the custom effects in {@link TimedEffect}: what each player has and until when, plus the listeners and the
 * per-tick work they need. Effects end early when the player dies, leaves, is cleansed or the round is over.
 */
public final class TimedEffects implements Listener, dev.tactical.paper.match.MatchLifecycleHook {

    private static TimedEffects instance;

    /** Revealing: each pulse lasts this long, the second one starts this long after the first. */
    static final int REVEAL_PULSE_TICKS = 20, REVEAL_SECOND_PULSE = 100;
    static final double VULNERABILITY = 1.25, WEAKNESS_DAMAGE = 0.75, WEAKNESS_MINING = -0.75;
    /** Freezing: half speed, jump height x0.5 = jump strength x0.707; 1 damage (half a heart) every 40 ticks. */
    static final double FREEZE_JUMP = Math.sqrt(0.5) - 1;
    static final int FREEZE_DAMAGE_EVERY = 40;
    static final String RING_SOUND = "effect.suppression_ring_loop";
    /** The ring loop file is 2 s long: replayed every 40 ticks while suppressed. */
    static final int RING_EVERY = 40;

    private final Plugin plugin;
    private final MatchService matches;
    private final NamespacedKey miningKey, jumpKey, speedKey;
    private final Map<UUID, EnumMap<TimedEffect.Kind, Long>> until = new HashMap<>();
    private final Map<UUID, UUID> sources = new HashMap<>(); // freezing: who froze them (kill credit)
    /** The centre of the burst whose effects are being applied right now (main thread), or null. */
    static Location burstAt;

    /** Tethering: how fast (blocks per tick) a tethered player is dragged towards the centre, and how close counts as there. */
    private static final double TETHER_PULL = 0.22, TETHER_CENTRE = 0.6;

    /** Tethering: where each tethered player is leashed and how long the leash is. */
    private final Map<UUID, Location> tetherAnchor = new HashMap<>();
    private final Map<UUID, Double> tetherLength = new HashMap<>();
    /** Siphoning: who drains them (heals from it, gets the kill). */
    private final Map<UUID, UUID> siphoners = new HashMap<>();
    /** Trailing: the points of each trail (kept until it ends) and its colour. */
    private final Map<UUID, List<Location>> trails = new HashMap<>();
    static final int SIPHON_EVERY = 20;
    static final double SIPHON_DAMAGE = 2.0;
    static final int TRAIL_MAX_POINTS = 400;
    private final Map<UUID, Location> recallAnchor = new HashMap<>();
    private final Map<UUID, Integer> recallTotal = new HashMap<>();
    /** Revealing bursts still to pulse. */
    private final List<Reveal> reveals = new ArrayList<>();
    /** viewer -> (target -> tick the glow ends). */
    private final Map<UUID, Map<UUID, Long>> revealed = new HashMap<>();
    /** Utility in each player's inventory when the buy phase ended (inventory slot -> stack), for illusions. */
    private final Map<UUID, Map<Integer, ItemStack>> buySnapshot = new ConcurrentHashMap<>();
    /** Suppressed players (read on network threads). */
    private static final Set<UUID> SUPPRESSED = ConcurrentHashMap.newKeySet();
    /** Players under an illusion and what their client is shown (read on network threads). */
    private static final Map<UUID, Illusion> ILLUSIONS = new ConcurrentHashMap<>();
    private final BukkitTask task;

    /** What an illusioned client sees: full health, and these (game) item stacks per inventory slot. */
    record Illusion(float health, Map<Integer, Object> items) {
    }

    private record Reveal(Location origin, UUID source, double radius, long at) {
    }

    TimedEffects(Plugin plugin, MatchService matches) {
        this.plugin = plugin;
        this.matches = matches;
        this.miningKey = new NamespacedKey(plugin, "weakness_mining");
        this.jumpKey = new NamespacedKey(plugin, "freezing_jump");
        this.speedKey = new NamespacedKey(plugin, "freezing_speed");
        instance = this;
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        matches.addHook(this);
    }

    static TimedEffects get() {
        return instance;
    }

    private static long now() {
        return Bukkit.getCurrentTick();
    }

    // ------------------------------------------------------------------ match hook: buy-phase snapshot

    @Override
    public CompletableFuture<Void> prepare(GameMatch match, MatchService.MatchRequest request) {
        match.bus().subscribe(MatchFlowEvent.BuyPhaseEnded.class, e -> {
            for (Player p : match.onlinePlayers()) {
                Map<Integer, ItemStack> snap = new HashMap<>();
                for (int i = 0; i < 36; i++) {
                    ItemStack it = p.getInventory().getItem(i);
                    if (isUtility(it)) snap.put(i, it.clone());
                }
                buySnapshot.put(p.getUniqueId(), snap);
            }
        });
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void teardown(GameMatch match) {
        for (var m : match.members()) buySnapshot.remove(m.uuid());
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

    /** Whether the player is recalling (its countdown owns the XP bar). */
    public static boolean recalling(UUID p) {
        TimedEffects t = instance;
        return t != null && t.has(p, TimedEffect.Kind.RECALLING);
    }

    /** Tells a constrained player why nothing happened. */
    public static boolean denyConstrained(Player p) {
        if (!constrained(p)) return false;
        dev.tactical.paper.hud.ActionBars.status(p, Component.text("Your utility is disabled", NamedTextColor.RED), 20);
        return true;
    }

    /** Whether {@code target} glows for {@code viewer} (revealing). */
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

    /** Whether the player is under an illusion (no health shown anywhere). */
    public static boolean illusioned(UUID player) {
        return ILLUSIONS.containsKey(player);
    }

    static Illusion illusion(UUID player) {
        return ILLUSIONS.get(player);
    }

    // ------------------------------------------------------------------ applying

    void apply(TimedEffect.Kind kind, Player target, Player source, int ticks) {
        apply(kind, target, source, ticks, 0);
    }

    void apply(TimedEffect.Kind kind, Player target, Player source, int ticks, double radius) {
        UUID id = target.getUniqueId();
        // weakness re-uses the old mining fatigue sound; suppression plays its sound before the mute starts
        if (kind == TimedEffect.Kind.SUPPRESSION) { // on the Voice channel: the mute must not swallow its own sound
            target.playSound(net.kyori.adventure.sound.Sound.sound(net.kyori.adventure.key.Key.key("tactical", "effect.suppression"),
                    net.kyori.adventure.sound.Sound.Source.VOICE, 1f, 1f));
        } else {
            CustomEffects.playEffectSound(target, kind == TimedEffect.Kind.WEAKNESS ? "mining_fatigue" : kind.id());
        }
        switch (kind) {
            case WEAVING -> {
                weave(target);
                return;
            }
            case REVEALING -> {
                return; // handled by reveal()
            }
            case RECALLING -> {
                if (!has(id, kind)) recallAnchor.put(id, target.getLocation().clone()); // a second recall keeps the first spot
                // the Enderman's teleport sound where it was triggered (the "away" sound)
                target.getWorld().playSound(target.getLocation(), org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, org.bukkit.SoundCategory.PLAYERS, 1f, 0.8f);
                recallTotal.put(id, ticks);
            }
            case SUPPRESSION -> {
                SUPPRESSED.add(id);
                ring(target);
                target.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, ticks, 0, false, false, true));
                target.addPotionEffect(new PotionEffect(PotionEffectType.DARKNESS, ticks + 20, 0, false, false, false)); // the dark vignette
            }
            case CONSTRAINING -> constrainCooldowns(target, ticks);
            case WEAKNESS -> {
                AttributeInstance mine = target.getAttribute(Attribute.BLOCK_BREAK_SPEED);
                if (mine != null && mine.getModifier(miningKey) == null) {
                    mine.addTransientModifier(new AttributeModifier(miningKey, WEAKNESS_MINING, AttributeModifier.Operation.MULTIPLY_SCALAR_1));
                }
            }
            case LEVITATION -> target.addPotionEffect(new PotionEffect(PotionEffectType.LEVITATION, ticks, 0, false, false, true));
            case FREEZING -> {
                if (source != null) sources.put(id, source.getUniqueId());
                AttributeInstance jump = target.getAttribute(Attribute.JUMP_STRENGTH);
                if (jump != null && jump.getModifier(jumpKey) == null) {
                    jump.addTransientModifier(new AttributeModifier(jumpKey, FREEZE_JUMP, AttributeModifier.Operation.MULTIPLY_SCALAR_1));
                }
                AttributeInstance speed = target.getAttribute(Attribute.MOVEMENT_SPEED);
                if (speed != null && speed.getModifier(speedKey) == null) {
                    speed.addTransientModifier(new AttributeModifier(speedKey, -0.5, AttributeModifier.Operation.MULTIPLY_SCALAR_1));
                }
                target.lockFreezeTicks(true);
                target.setFreezeTicks(target.getMaxFreezeTicks()); // frozen hearts and the powdered snow overlay
            }
            case ILLUSION -> startIllusion(target);
            case TETHERING -> {
                if (!has(id, kind)) { // leashed to the centre of the burst (no burst: where it hit them)
                    Location c = burstAt != null && burstAt.getWorld().equals(target.getWorld()) ? burstAt : target.getLocation();
                    tetherAnchor.put(id, c.clone());
                }
                tetherLength.put(id, radius > 0 ? radius : 4.0);
                target.getWorld().playSound(target.getLocation(), org.bukkit.Sound.ITEM_LEAD_TIED, org.bukkit.SoundCategory.PLAYERS, 1f, 0.8f);
            }
            case SIPHONING -> {
                if (source != null && !source.equals(target)) siphoners.put(id, source.getUniqueId());
            }
            case TRAILING -> trails.computeIfAbsent(id, k -> new ArrayList<>());
            case MIMIC -> {
                Doubles d = Doubles.get();
                if (d != null) d.startMimic(target);
            }
            default -> { }
        }
        EnumMap<TimedEffect.Kind, Long> m = until.computeIfAbsent(id, k -> new EnumMap<>(TimedEffect.Kind.class));
        m.merge(kind, now() + ticks, Math::max);
    }

    /** The ringing loop, on the Voice channel (the only sounds the suppression mute lets through). */
    private static void ring(Player p) {
        p.playSound(net.kyori.adventure.sound.Sound.sound(net.kyori.adventure.key.Key.key("tactical", RING_SOUND),
                net.kyori.adventure.sound.Sound.Source.VOICE, 0.8f, 1f));
    }

    /** Constraining: every utility item shows the hotbar cooldown sweep for the duration (and cannot be used). */
    private static final Material[] UTILITY_MATERIALS = {Material.COBWEB, Material.TNT, Material.INFESTED_STONE, Material.GOLDEN_APPLE,
            Material.ENCHANTED_GOLDEN_APPLE, Material.POTION, Material.SPLASH_POTION, Material.LINGERING_POTION};

    private static void constrainCooldowns(Player p, int ticks) {
        p.setCooldown(ItemService.SHOT_COOLDOWN_GROUP, Math.max(ticks, p.getCooldown(ItemService.SHOT_COOLDOWN_GROUP))); // custom items' group
        for (Material m : UTILITY_MATERIALS) p.setCooldown(m, ticks);
    }

    private void startIllusion(Player p) {
        Map<Integer, Object> items = new HashMap<>();
        Map<Integer, ItemStack> snap = buySnapshot.getOrDefault(p.getUniqueId(), Map.of());
        for (Map.Entry<Integer, ItemStack> e : snap.entrySet()) {
            Object nms = nmsCopy(e.getValue());
            if (nms != null) items.put(e.getKey(), nms);
        }
        var maxAttr = p.getAttribute(Attribute.MAX_HEALTH);
        float max = (float) (maxAttr == null ? 20 : maxAttr.getValue());
        ILLUSIONS.put(p.getUniqueId(), new Illusion(max, items));
        p.sendHealthUpdate(max, p.getFoodLevel(), p.getSaturation()); // no low-health shaking
        // a Wither shown to this player only (no damage): the pack draws withered hearts invisible
        p.sendPotionEffectChange(p, new PotionEffect(PotionEffectType.WITHER, 20 * 60 * 5, 0, false, false, false));
        p.updateInventory(); // rewritten on the way out: the bought utility looks untouched
    }

    private static java.lang.reflect.Method asNmsCopy;

    private static Object nmsCopy(ItemStack it) {
        try {
            if (asNmsCopy == null) {
                Class<?> craft = Class.forName("org.bukkit.craftbukkit.inventory.CraftItemStack", true, Bukkit.getServer().getClass().getClassLoader());
                asNmsCopy = craft.getMethod("asNMSCopy", ItemStack.class);
            }
            return asNmsCopy.invoke(null, it);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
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
        p.getWorld().playSound(p.getLocation(), org.bukkit.Sound.BLOCK_COBWEB_PLACE, 1f, 0.8f);
    }

    /**
     * Revealing (the glowing throwable / shot): opponents of {@code source} within {@code radius} of {@code origin},
     * with no block in between, glow for the source's whole team for 1 s; checked again 5 s later. Returns how many
     * opponents the first pulse reveals.
     */
    public int reveal(Location origin, Player source, double radius) {
        if (source == null) return 0;
        int n = pulse(origin, source.getUniqueId(), radius);
        reveals.add(new Reveal(origin.clone(), source.getUniqueId(), radius, now() + REVEAL_SECOND_PULSE));
        return n;
    }

    private int pulse(Location origin, UUID sourceId, double radius) {
        GameMatch m = matches.matchOf(sourceId).orElse(null);
        MatchMember me = m == null ? null : m.member(sourceId).orElse(null);
        if (me == null) return 0;
        List<UUID> viewers = new ArrayList<>();
        for (MatchMember mm : m.members()) if (mm.team() == me.team()) viewers.add(mm.uuid());
        int n = 0;
        for (MatchMember mm : m.members()) {
            if (mm.team() == me.team()) continue;
            Player t = Bukkit.getPlayer(mm.uuid());
            if (t == null || !t.getWorld().equals(origin.getWorld())) continue;
            if (!m.flow().participant(mm.uuid()).map(Participant::active).orElse(false)) continue;
            if (!inSight(origin, t, radius)) continue;
            n++;
            for (UUID v : viewers) revealed.computeIfAbsent(v, k -> new HashMap<>()).put(t.getUniqueId(), now() + REVEAL_PULSE_TICKS);
        }
        Player src = Bukkit.getPlayer(sourceId);
        if (src != null) src.playSound(src.getLocation(), org.bukkit.Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 0.8f, 1.6f);
        return n;
    }

    /** Within the radius of the origin, with nothing solid between the origin and the player's eyes or body. */
    private static boolean inSight(Location origin, Player t, double radius) {
        for (Location target : new Location[]{t.getEyeLocation(), t.getLocation().add(0, 0.9, 0)}) {
            org.bukkit.util.Vector to = target.toVector().subtract(origin.toVector());
            double d = to.length();
            if (d > radius) continue;
            if (d < 0.5) return true;
            if (origin.getWorld().rayTraceBlocks(origin, to.normalize(), d, org.bukkit.FluidCollisionMode.NEVER, true) == null) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ ending

    /** Ends every effect on the player (cleanse, death, round over). */
    public void clear(Player p) {
        UUID id = p.getUniqueId();
        EnumMap<TimedEffect.Kind, Long> m = until.remove(id);
        if (m != null) for (TimedEffect.Kind k : m.keySet()) end(p, k, false);
        revealed.remove(id);
    }

    /** Ends one effect early (e.g. a mimic broken by a hit). */
    public void end(Player p, TimedEffect.Kind k) {
        EnumMap<TimedEffect.Kind, Long> m = until.get(p.getUniqueId());
        if (m == null || m.remove(k) == null) return;
        if (m.isEmpty()) until.remove(p.getUniqueId());
        end(p, k, false);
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
                    back.setYaw(p.getLocation().getYaw());
                    back.setPitch(p.getLocation().getPitch());
                    p.teleport(back);
                    // the "appear" sound where they come back
                    p.getWorld().playSound(back, org.bukkit.Sound.ENTITY_ENDERMAN_TELEPORT, org.bukkit.SoundCategory.PLAYERS, 1f, 1.2f);
                }
            }
            case SUPPRESSION -> {
                SUPPRESSED.remove(id);
                p.stopSound(net.kyori.adventure.sound.SoundStop.named(net.kyori.adventure.key.Key.key("tactical", RING_SOUND)));
                if (expired) CustomEffects.playEffectSound(p, "suppression_end");
                p.removePotionEffect(PotionEffectType.SLOWNESS);
                p.removePotionEffect(PotionEffectType.DARKNESS);
            }
            case CONSTRAINING -> {
                if (!expired) { // cleansed early: the cooldown sweep goes too
                    p.setCooldown(ItemService.SHOT_COOLDOWN_GROUP, 0);
                    for (Material mat : UTILITY_MATERIALS) p.setCooldown(mat, 0);
                }
            }
            case WEAKNESS -> {
                AttributeInstance mine = p.getAttribute(Attribute.BLOCK_BREAK_SPEED);
                if (mine != null) mine.removeModifier(miningKey);
            }
            case LEVITATION -> {
                p.removePotionEffect(PotionEffectType.LEVITATION);
                CustomEffects.noFallDamageUntilLanded(p); // floating down is not a fall
            }
            case FREEZING -> {
                sources.remove(id);
                AttributeInstance jump = p.getAttribute(Attribute.JUMP_STRENGTH);
                if (jump != null) jump.removeModifier(jumpKey);
                AttributeInstance speed = p.getAttribute(Attribute.MOVEMENT_SPEED);
                if (speed != null) speed.removeModifier(speedKey);
                p.lockFreezeTicks(false);
                p.setFreezeTicks(0);
            }
            case TETHERING -> {
                tetherAnchor.remove(id);
                tetherLength.remove(id);
            }
            case SIPHONING -> siphoners.remove(id);
            case TRAILING -> trails.remove(id);
            case MIMIC -> {
                Doubles d = Doubles.get();
                if (d != null) d.stopMimic(p);
            }
            case ILLUSION -> {
                ILLUSIONS.remove(id);
                p.sendPotionEffectChangeRemove(p, PotionEffectType.WITHER);
                PotionEffect realWither = p.getPotionEffect(PotionEffectType.WITHER);
                if (realWither != null) p.sendPotionEffectChange(p, realWither);
                p.sendHealthUpdate(); // the real health
                p.updateInventory(); // the real items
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
                ILLUSIONS.remove(id);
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
                    continue;
                }
                switch (k) {
                    case RECALLING -> {
                        int total = Math.max(1, recallTotal.getOrDefault(id, 200));
                        float left = (u - now) / (float) total;
                        p.sendExperienceChange(Math.max(0f, Math.min(1f, left)), (int) Math.ceil((u - now) / 20.0)); // countdown
                    }
                    case FREEZING -> tickFreezing(p, u, now);
                    case TETHERING -> tickTether(p);
                    case SIPHONING -> {
                        if ((u - now) % SIPHON_EVERY == 0) siphonMark(p);
                    }
                    case TRAILING -> tickTrail(p, now);
                    case SUPPRESSION -> {
                        if ((u - now) % RING_EVERY == 0 && u - now >= RING_EVERY / 2) ring(p);
                    }
                    default -> { }
                }
            }
            if (m.isEmpty()) until.remove(id);
        }
        // revealing: second pulses
        for (Reveal r : new ArrayList<>(reveals)) {
            if (r.at() > now) continue;
            reveals.remove(r);
            pulse(r.origin(), r.source(), r.radius());
        }
        revealed.values().removeIf(mm -> {
            mm.values().removeIf(end -> end <= now);
            return mm.isEmpty();
        });
    }

    /**
     * For the whole duration the player is dragged towards the anchor (the burst centre), slowing down near it; past the
     * leash length they are put back on its edge. The leash is drawn.
     */
    private void tickTether(Player p) {
        Location anchor = tetherAnchor.get(p.getUniqueId());
        if (anchor == null || !anchor.getWorld().equals(p.getWorld())) return;
        double len = tetherLength.getOrDefault(p.getUniqueId(), 4.0);
        Location at = p.getLocation();
        org.bukkit.util.Vector off = at.toVector().subtract(anchor.toVector());
        double flat = Math.hypot(off.getX(), off.getZ());
        if (flat > len + 1.0) { // got away: put them back on the edge of the leash
            Location edge = anchor.clone().add(off.getX() / flat * len, 0, off.getZ() / flat * len);
            edge.setY(at.getY());
            edge.setYaw(at.getYaw());
            edge.setPitch(at.getPitch());
            p.teleport(edge);
        } else if (flat > TETHER_CENTRE) { // dragged in: full speed out there, easing off in the last 1.5 blocks
            double speed = Math.min(TETHER_PULL, flat * 0.15);
            org.bukkit.util.Vector v = p.getVelocity();
            p.setVelocity(new org.bukkit.util.Vector(-off.getX() / flat * speed, v.getY(), -off.getZ() / flat * speed));
        }
        if (now() % 2 == 0) { // the leash: a dotted line from the anchor to their waist
            Location from = anchor.clone().add(0, 0.6, 0), to = at.clone().add(0, 0.9, 0);
            org.bukkit.util.Vector step = to.toVector().subtract(from.toVector());
            int n = (int) Math.max(2, Math.ceil(step.length() * 3));
            step.multiply(1.0 / n);
            org.bukkit.Particle.DustOptions rope = new org.bukkit.Particle.DustOptions(org.bukkit.Color.fromRGB(
                    dev.tactical.engine.pack.EffectPalette.CUSTOM.get("tethering")), 0.7f);
            Location c = from.clone();
            for (int i = 0; i <= n; i++) {
                p.getWorld().spawnParticle(org.bukkit.Particle.DUST, c, 1, 0, 0, 0, 0, rope, true);
                c.add(step);
            }
        }
    }

    /** Siphoning, while it lasts: red swirls on the siphoned player once a second. */
    private void siphonMark(Player p) {
        org.bukkit.Color red = org.bukkit.Color.fromRGB(dev.tactical.engine.pack.EffectPalette.CUSTOM.get("siphoning"));
        p.getWorld().spawnParticle(org.bukkit.Particle.DUST, p.getLocation().add(0, 1, 0), 8, 0.25, 0.4, 0.25, 0,
                new org.bukkit.Particle.DustOptions(red, 1.0f), true);
    }

    /**
     * Siphoning: whoever hurts a siphoned player (any opponent of theirs, not only the thrower) heals what the hit
     * took from them; a red line runs from the victim to the healer.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onSiphonedHit(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player victim) || !has(victim.getUniqueId(), TimedEffect.Kind.SIPHONING)) return;
        if (!dev.tactical.paper.arena.KillMethods.landed(e)) return;
        Player by = dev.tactical.paper.arena.KillMethods.attacker(e);
        if (by == null || by.equals(victim) || !alive(by)) return;
        GameMatch m = matches.matchOf(victim.getUniqueId()).orElse(null);
        if (m == null || m.member(by.getUniqueId()).map(dev.tactical.paper.match.MatchMember::team).orElse(null)
                == m.member(victim.getUniqueId()).map(dev.tactical.paper.match.MatchMember::team).orElse(null)) return;
        double dealt = Math.min(e.getFinalDamage(), victim.getHealth() + victim.getAbsorptionAmount());
        if (dealt <= 0) return;
        var max = by.getAttribute(Attribute.MAX_HEALTH);
        by.setHealth(Math.min(max != null ? max.getValue() : 20.0, by.getHealth() + dealt));
        by.getWorld().spawnParticle(org.bukkit.Particle.HEART, by.getLocation().add(0, 2.1, 0), 1, 0.1, 0.1, 0.1, 0);
        org.bukkit.Particle.DustOptions red = new org.bukkit.Particle.DustOptions(org.bukkit.Color.fromRGB(
                dev.tactical.engine.pack.EffectPalette.CUSTOM.get("siphoning")), 0.8f);
        Location from = victim.getLocation().add(0, 1, 0), to = by.getLocation().add(0, 1, 0);
        if (!from.getWorld().equals(to.getWorld())) return;
        org.bukkit.util.Vector step = to.toVector().subtract(from.toVector());
        int n = (int) Math.min(40, Math.max(2, Math.ceil(step.length() * 2)));
        step.multiply(1.0 / n);
        for (int i = 0; i <= n; i++) victim.getWorld().spawnParticle(org.bukkit.Particle.DUST, from.clone().add(step.clone().multiply(i)), 1, 0, 0, 0, 0, red, true);
    }

    /** Trailing: a point every half block they move; every point is redrawn until the effect ends. */
    private void tickTrail(Player p, long now) {
        List<Location> pts = trails.computeIfAbsent(p.getUniqueId(), k -> new ArrayList<>());
        Location feet = p.getLocation().add(0, 0.1, 0);
        if (pts.isEmpty() || !pts.getLast().getWorld().equals(feet.getWorld()) || pts.getLast().distanceSquared(feet) > 0.25) {
            pts.add(feet);
            if (pts.size() > TRAIL_MAX_POINTS) pts.removeFirst();
        }
        if (now % 5 != 0) return;
        org.bukkit.Particle.DustOptions dust = new org.bukkit.Particle.DustOptions(org.bukkit.Color.fromRGB(
                dev.tactical.engine.pack.EffectPalette.CUSTOM.get("trailing")), 0.9f);
        for (Location l : pts) if (l.getWorld().equals(p.getWorld())) p.getWorld().spawnParticle(org.bukkit.Particle.DUST, l, 1, 0, 0, 0, 0, dust, true);
    }

    private void tickFreezing(Player p, long until, long now) {
        p.setFreezeTicks(p.getMaxFreezeTicks());
        if ((until - now) % FREEZE_DAMAGE_EVERY == 0) {
            UUID src = sources.get(p.getUniqueId());
            Player by = src == null ? null : Bukkit.getPlayer(src);
            dev.tactical.paper.arena.KillMethods.pending(p, "freezing", by);
            p.damage(1.0, org.bukkit.damage.DamageSource.builder(org.bukkit.damage.DamageType.FREEZE).build());
        }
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

    /** Vanilla freezing (powdered snow) does not hurt: only the effect's own ticks do. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onVanillaFreeze(EntityDamageEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.FREEZE && e.getEntity() instanceof Player p
                && has(p.getUniqueId(), TimedEffect.Kind.FREEZING) && !"freezing".equals(pendingFreeze(p))) {
            e.setCancelled(true);
        }
    }

    private static String pendingFreeze(Player p) {
        return dev.tactical.paper.arena.KillMethods.pendingMethod(p.getUniqueId());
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

    static boolean isUtility(ItemStack it) {
        if (it == null || it.getType().isAir()) return false;
        Material m = it.getType();
        ItemCategory c = ItemCategory.of(m);
        if (c == ItemCategory.WEAPON || c == ItemCategory.ARMOR || c == ItemCategory.AMMO) return false;
        for (Material u : UTILITY_MATERIALS) if (u == m) return true;
        return it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(new NamespacedKey("tactical", "item_id"));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        clear(e.getPlayer());
        SUPPRESSED.remove(e.getPlayer().getUniqueId());
        ILLUSIONS.remove(e.getPlayer().getUniqueId());
    }

    void shutdown() {
        task.cancel();
        for (UUID id : new ArrayList<>(until.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) clear(p);
        }
        until.clear();
        SUPPRESSED.clear();
        ILLUSIONS.clear();
        instance = null;
    }
}
