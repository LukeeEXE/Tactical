package dev.tactical.paper.item;

import dev.tactical.engine.match.Participant;
import dev.tactical.engine.state.MatchState;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.CustomModelData;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowball;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Timed throwable potions ({@code type: throwable}).
 * <ul>
 *   <li>Right-click throws it like a snowball (with its flight sound following it). On the first block or player it
 *       hits it becomes a resting item there and its fuse ({@code fuse-ticks}, 2 s) starts.</li>
 *   <li>Left-click lights the fuse in your hand ({@code prime-ticks}, 5 s); the fuse keeps running when you throw it,
 *       so a primed potion can burst in the air, or in your hand if you hold it too long.</li>
 *   <li>While the fuse burns the item shows fuse frames 1-5 (custom_model_data float 0) over the fuse's length.</li>
 *   <li>The burst: one of three explosion sounds, a dust cloud in the item's colour, and the effects on every player
 *       in {@code radius} blocks in line of sight: opponents (and the thrower) for a negative item, teammates (and
 *       the thrower) for a positive one. A direct hit on an opponent deals half a heart. The thrower hears one "pling" if it hit anyone.</li>
 * </ul>
 */
public final class ThrowableService implements Listener {

    /** Mono sounds (fade with distance): 2 s / 5 s fuses (quiet), and the flight sound repeated every 10 ticks. */
    private static final String FUSE_SHORT = "tactical:throwable.fuse_2s",
            TRAVEL = "tactical:throwable.travel";
    private static final float FUSE_VOLUME = 0.3f;
    private static final long TRAVEL_EVERY = 10;
    private static final String EXPLODE = "tactical:throwable.explode";
    private static final double THROW_SPEED = 1.5;

    private final Plugin plugin;
    private final MatchService matches;
    private final ItemService items;
    private BukkitTask task;
    private long now;

    /** A lit potion still in a player's inventory (left-click). */
    private record Primed(ItemDefinition def, int slot, long lit) {
    }

    /** A thrown potion: flying (snowball) or resting (item); {@code fuseStart}/{@code fuseEnd} = -1 while not lit. */
    private static final class Live {
        final ItemDefinition def;
        final UUID thrower;
        final ItemStack look;
        Snowball flying;
        Item resting;
        long fuseStart = -1, fuseEnd = -1, thrownAt;
        boolean shortFuse;
        /** Lit in the hand: the last 0.5 s piece of the 5 s fuse played (0 = not lit in the hand). */
        int lastPiece;

        Live(ItemDefinition def, UUID thrower, ItemStack look) {
            this.def = def;
            this.thrower = thrower;
            this.look = look;
        }

        Location location() {
            return flying != null && flying.isValid() ? flying.getLocation() : resting != null && resting.isValid() ? resting.getLocation() : null;
        }

        void remove() {
            if (flying != null && flying.isValid()) flying.remove();
            if (resting != null && resting.isValid()) resting.remove();
        }
    }

    private final Map<UUID, Primed> primed = new HashMap<>();
    /** Last 0.5 s piece of the 5 s fuse played on a player holding a lit potion. */
    private final Map<UUID, Integer> primedPiece = new HashMap<>();
    private final List<Live> live = new ArrayList<>();

    ThrowableService(Plugin plugin, MatchService matches, ItemService items) {
        instance = this;
        this.plugin = plugin;
        this.matches = matches;
        this.items = items;
    }

    void start() {
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    void stop() {
        if (task != null) task.cancel();
        for (Live l : live) l.remove();
        live.clear();
        for (Cloud c : clouds) c.remove();
        clouds.clear();
        for (Smoke sm : smokes) endSmoke(sm, false);
        smokes.clear();
        primed.clear();
    }

    // ------------------------------------------------------------------ input

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        ItemStack item = e.getItem();
        ItemDefinition d = items.definitionOf(item).orElse(null);
        if (d == null || d.throwable() == null) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        if (liveMatchOf(p) == null) return;
        Action a = e.getAction();
        if (a == Action.LEFT_CLICK_AIR || a == Action.LEFT_CLICK_BLOCK) {
            if (!d.throwable().primable() || primed.containsKey(p.getUniqueId())) return; // impact / lingering: no priming
            primed.put(p.getUniqueId(), new Primed(d, p.getInventory().getHeldItemSlot(), now));
            primedPiece.put(p.getUniqueId(), 1);
            fuse(p, piece(1));
            setFrame(item, 1);
        } else if (a == Action.RIGHT_CLICK_AIR || a == Action.RIGHT_CLICK_BLOCK) {
            throwFrom(p, d, item);
        }
    }

    private void throwFrom(Player p, ItemDefinition d, ItemStack item) {
        Primed pr = primed.get(p.getUniqueId());
        ItemStack look = item.clone();
        look.setAmount(1);
        Snowball ball = p.launchProjectile(Snowball.class, p.getLocation().getDirection().multiply(THROW_SPEED));
        if (!ball.isValid()) return; // launch cancelled (e.g. outside a live round): stays lit in the hand
        primed.remove(p.getUniqueId());
        Integer heldPiece = primedPiece.remove(p.getUniqueId());
        ball.setItem(look);
        item.setAmount(item.getAmount() - 1);
        if (item.getAmount() > 0) setFrame(item, 0);
        Live l = new Live(d, p.getUniqueId(), look);
        l.flying = ball;
        l.thrownAt = now;
        if (pr != null) {
            l.fuseStart = pr.lit();
            l.fuseEnd = pr.lit() + d.throwable().primeTicks();
            // the fuse leaves the hand: stop its current piece on the player and restart it on the potion
            int pc = heldPiece == null ? pieceAt(now - pr.lit(), d.throwable().primeTicks()) : heldPiece;
            stopSound(p.getWorld(), piece(pc));
            fuse(ball, piece(pc));
            l.lastPiece = pc;
        }
        live.add(l);
        p.getWorld().playSound(ball, TRAVEL, SoundCategory.PLAYERS, 1f, 1f); // follows it, repeated in tick()
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_SNOWBALL_THROW, SoundCategory.PLAYERS, 0.8f, 0.7f);
    }

    /**
     * Timed potion: the first block or (non-teammate) player hit, it drops there and, if not lit yet, its fuse starts.
     * Throwable potion: bursts right there on any block or player, teammates included.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onHit(ProjectileHitEvent e) {
        if (!(e.getEntity() instanceof Snowball ball)) return;
        Live l = null;
        for (Live x : live) if (x.flying == ball) l = x;
        if (l == null) return;
        boolean impact = l.def.throwable().impact();
        if (e.isCancelled() && !impact) return; // passed through a teammate: keeps flying
        e.setCancelled(true); // no snowball knockback
        Location at = ball.getLocation();
        Vector v = ball.getVelocity();
        ball.remove();
        l.flying = null;
        // A direct hit on an opponent deals half a heart (credited to the thrower).
        if (e.getHitEntity() instanceof Player victim && isOpponent(l.thrower, victim)) {
            Player thrower = Bukkit.getPlayer(l.thrower);
            victim.damage(1.0, thrower);
        }
        if (impact) {
            live.remove(l);
            Location burst = v.lengthSquared() > 1e-6 ? at.clone().subtract(v.clone().normalize().multiply(0.2)) : at;
            explode(burst, l.def, l.thrower);
            return;
        }
        // Bounces off blocks AND players the same way (a player's "surface" faces from their body towards the potion).
        Vector normal = e.getHitBlockFace() != null ? e.getHitBlockFace().getDirection()
                : e.getHitEntity() != null ? at.toVector().subtract(e.getHitEntity().getBoundingBox().getCenter()).setY(0) : null;
        Vector bounce = normal != null && normal.lengthSquared() > 1e-6
                ? reflect(v, normal).multiply(0.25)
                : v.clone().multiply(-0.25).setY(0.1);
        Location drop = at.clone().subtract(v.clone().normalize().multiply(0.15)); // a little back from the surface
        l.resting = at.getWorld().dropItem(drop, l.look.clone(), i -> {
            i.setPickupDelay(Integer.MAX_VALUE);
            i.setCanMobPickup(false);
            i.setInvulnerable(true);
            i.setPersistent(false);
            i.setUnlimitedLifetime(true);
            i.setVelocity(bounce);
        });
        if (l.lastPiece > 0) fuse(l.resting, piece(l.lastPiece)); // the piece playing on the snowball moves down too
        if (l.fuseEnd < 0) {
            l.fuseStart = now;
            l.fuseEnd = now + l.def.throwable().fuseTicks();
            fuse(l.resting, FUSE_SHORT);
            l.shortFuse = true;
        }
    }

    private static Vector reflect(Vector v, Vector normal) {
        Vector n = normal.clone().normalize();
        return v.clone().subtract(n.multiply(2 * v.dot(n)));
    }

    // ------------------------------------------------------------------ ticking

    private void tick() {
        now++;
        Iterator<Map.Entry<UUID, Primed>> it = primed.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Primed> e = it.next();
            Player p = Bukkit.getPlayer(e.getKey());
            Primed pr = e.getValue();
            if (p == null || liveMatchOf(p) == null) {
                if (p != null) resetFrame(p, pr);
                it.remove();
                primedPiece.remove(e.getKey());
                continue;
            }
            long total = pr.def().throwable().primeTicks();
            ItemStack held = p.getInventory().getItem(pr.slot());
            if (now - pr.lit() >= total) { // held too long: it bursts in the hand
                it.remove();
                primedPiece.remove(e.getKey());
                if (held != null && pr.def().equals(items.definitionOf(held).orElse(null))) {
                    held.setAmount(held.getAmount() - 1);
                    if (held.getAmount() > 0) setFrame(held, 0);
                }
                explode(p.getLocation().add(0, 1, 0), pr.def(), p.getUniqueId());
                continue;
            }
            if (held != null && pr.def().equals(items.definitionOf(held).orElse(null))) {
                setFrame(held, frame(now - pr.lit(), total));
            }
            int pc = pieceAt(now - pr.lit(), total);
            if (pc > primedPiece.getOrDefault(p.getUniqueId(), 0)) {
                fuse(p, piece(pc));
                primedPiece.put(p.getUniqueId(), pc);
            }
        }
        tickClouds();
        tickSmokes();
        Iterator<Live> li = live.iterator();
        while (li.hasNext()) {
            Live l = li.next();
            Location at = l.location();
            if (at == null || matches.matchOf(l.thrower).isEmpty()) { // gone, or its match ended
                l.remove();
                li.remove();
                continue;
            }
            if (l.flying != null && (now - l.thrownAt) % TRAVEL_EVERY == 0 && now > l.thrownAt) {
                at.getWorld().playSound(l.flying, TRAVEL, SoundCategory.PLAYERS, 1f, 1f);
            }
            if (l.fuseEnd < 0) continue;
            if (now >= l.fuseEnd) {
                li.remove();
                l.remove();
                explode(at, l.def, l.thrower);
                continue;
            }
            if (l.lastPiece > 0) { // a lit (primed) fuse: the next 0.5 s piece plays on the potion, wherever it is now
                int pc = pieceAt(now - l.fuseStart, l.fuseEnd - l.fuseStart);
                if (pc > l.lastPiece) {
                    fuse(l.flying != null ? l.flying : l.resting, piece(pc));
                    l.lastPiece = pc;
                }
            }
            int f = frame(now - l.fuseStart, l.fuseEnd - l.fuseStart);
            if (frameOf(l.look) != f) {
                setFrame(l.look, f);
                if (l.flying != null) l.flying.setItem(l.look.clone());
                if (l.resting != null) l.resting.setItemStack(l.look.clone());
            }
        }
    }

    /** Fuse frame 1-5 spread over the fuse's whole length. */
    private static int frame(long elapsed, long total) {
        return (int) Math.max(1, Math.min(5, 1 + elapsed * 5 / Math.max(1, total)));
    }

    private static int frameOf(ItemStack item) {
        CustomModelData d = item.getData(DataComponentTypes.CUSTOM_MODEL_DATA);
        return d == null || d.floats().isEmpty() ? 0 : Math.round(d.floats().get(0));
    }

    private static void setFrame(ItemStack item, int frame) {
        if (frameOf(item) == frame) return;
        if (frame == 0) item.unsetData(DataComponentTypes.CUSTOM_MODEL_DATA);
        else item.setData(DataComponentTypes.CUSTOM_MODEL_DATA, CustomModelData.customModelData().addFloat(frame).build());
    }

    private void resetFrame(Player p, Primed pr) {
        ItemStack held = p.getInventory().getItem(pr.slot());
        if (held != null && pr.def().equals(items.definitionOf(held).orElse(null))) setFrame(held, 0);
    }

    // ------------------------------------------------------------------ burst

    private void explode(Location at, ItemDefinition d, UUID thrower) {
        if (d.throwable().cloud() != null) {
            if (d.throwable().cloud().smoke()) startSmoke(at, d, thrower);
            else startCloud(at, d, thrower);
            return;
        }
        World w = at.getWorld();
        double r = d.throwable().radius();
        // Mono: fades with distance (audible up to 32 blocks at volume 2); the client picks one of three variants.
        w.playSound(at, EXPLODE, SoundCategory.PLAYERS, 2f, 1f);
        Color c = Color.fromRGB(d.color().value());
        // The burst shows its radius: a sphere of small dust points (evenly spread), briefly. Small dust dies quickly.
        Particle.DustOptions dot = new Particle.DustOptions(c, 0.9f);
        int points = (int) Math.max(120, Math.round(4 * Math.PI * r * r * 3)); // ~3 points per square block
        double golden = Math.PI * (3 - Math.sqrt(5));
        for (int i = 0; i < points; i++) {
            double y = 1 - 2.0 * (i + 0.5) / points;
            double ring = Math.sqrt(1 - y * y);
            double a = golden * i;
            w.spawnParticle(Particle.DUST, at.getX() + Math.cos(a) * ring * r, at.getY() + y * r, at.getZ() + Math.sin(a) * ring * r,
                    1, 0, 0, 0, 0, dot, true);
        }
        w.spawnParticle(Particle.DUST, at, 12, 0.25, 0.25, 0.25, 0, new Particle.DustOptions(c, 1.6f), true);

        GameMatch m = matches.matchOf(thrower).orElse(null);
        if (m == null) return;
        MatchMember by = m.member(thrower).orElse(null);
        if (by == null) return;
        boolean positive = d.polarity() == ItemEffect.Polarity.POSITIVE;
        Player source = Bukkit.getPlayer(thrower);
        int hit = 0;
        for (MatchMember mm : m.members()) {
            Player t = Bukkit.getPlayer(mm.uuid());
            if (t == null || !t.getWorld().equals(w)) continue;
            if (!m.flow().participant(mm.uuid()).map(Participant::active).orElse(false)) continue;
            boolean teammate = mm.team() == by.team();
            boolean self = mm.uuid().equals(thrower);
            // positive: teammates and the thrower; negative: opponents and the thrower (never teammates)
            if (!self && positive != teammate) continue;
            Location body = t.getLocation().add(0, 0.9, 0);
            if (body.distance(at) > r + 0.3 || !inSight(at, t)) continue;
            Player by2 = source != null ? source : t;
            CustomEffects.withItemColor(c, () -> {
                for (ItemEffect e : d.effects()) e.apply(t, by2);
            });
            hit++;
        }
        if (hit > 0 && source != null) {
            // one "pling" for the thrower, however many players it hit
            source.playSound(source.getLocation(), Sound.ENTITY_ARROW_HIT_PLAYER, SoundCategory.PLAYERS, 1f, 1f);
        }
    }

    private boolean isOpponent(UUID thrower, Player p) {
        GameMatch m = matches.matchOf(thrower).orElse(null);
        if (m == null) return false;
        MatchMember a = m.member(thrower).orElse(null);
        MatchMember b = m.member(p.getUniqueId()).orElse(null);
        return a != null && b != null && a.team() != b.team()
                && m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false);
    }

    // ------------------------------------------------------------------ lingering cloud

    private static final String CLOUD_START = "tactical:throwable.cloud_start", CLOUD_LOOP = "tactical:throwable.cloud_loop",
            CLOUD_END = "tactical:throwable.cloud_end";
    private static final long CLOUD_LOOP_TICKS = 80, CLOUD_GROW_TICKS = 10, CLOUD_APPLY_EVERY = 20;

    /**
     * A lingering cloud: a vanilla area-effect cloud for the look (particles in the item's colour, no vanilla
     * effects), growing to its radius over half a second like a vanilla one; the plugin applies the item's effects
     * every second to players standing in it (same who-is-affected rules as the burst). The first application per
     * player plays the effect sound, later ones are silent.
     */
    private static final class Cloud {
        final ItemDefinition def;
        final UUID thrower;
        final org.bukkit.entity.AreaEffectCloud look;
        final long start, end;
        final java.util.Set<UUID> reached = new java.util.HashSet<>();
        boolean plinged;

        Cloud(ItemDefinition def, UUID thrower, org.bukkit.entity.AreaEffectCloud look, long start, long end) {
            this.def = def;
            this.thrower = thrower;
            this.look = look;
            this.start = start;
            this.end = end;
        }

        void remove() {
            if (look.isValid()) look.remove();
        }
    }

    private final List<Cloud> clouds = new ArrayList<>();

    private void startCloud(Location at, ItemDefinition d, UUID thrower) {
        World w = at.getWorld();
        ItemDefinition.Cloud spec = d.throwable().cloud();
        w.playSound(at, CLOUD_START, SoundCategory.PLAYERS, 1.5f, 1f);
        Location ground = at.clone();
        for (int i = 0; i < 4 && ground.getBlock().getRelative(org.bukkit.block.BlockFace.DOWN).isPassable(); i++) {
            ground.subtract(0, 1, 0);
        }
        ground.setY(Math.floor(ground.getY()));
        org.bukkit.entity.AreaEffectCloud look = w.spawn(ground, org.bukkit.entity.AreaEffectCloud.class, c -> {
            c.setColor(Color.fromRGB(d.color().value()));
            c.setRadius(0.5f);
            c.setRadiusPerTick(0f);
            c.setRadiusOnUse(0f);
            c.setDurationOnUse(0);
            c.setWaitTime(0);
            c.setDuration(spec.ticks() + 5);
            c.setReapplicationDelay(Integer.MAX_VALUE);
            c.setPersistent(false);
        });
        Cloud cloud = new Cloud(d, thrower, look, now, now + spec.ticks());
        clouds.add(cloud);
        w.playSound(look, CLOUD_LOOP, SoundCategory.PLAYERS, 1f, 1f);
    }

    private void tickClouds() {
        Iterator<Cloud> it = clouds.iterator();
        while (it.hasNext()) {
            Cloud c = it.next();
            ItemDefinition.Cloud spec = c.def.throwable().cloud();
            if (!c.look.isValid() || now >= c.end || matches.matchOf(c.thrower).isEmpty()) {
                it.remove();
                Location at = c.look.isValid() ? c.look.getLocation() : null;
                c.remove();
                if (at != null) {
                    stopSound(at.getWorld(), CLOUD_LOOP);
                    at.getWorld().playSound(at, CLOUD_END, SoundCategory.PLAYERS, 1.5f, 1f);
                }
                continue;
            }
            long age = now - c.start;
            if (age <= CLOUD_GROW_TICKS) { // spreads out from the burst, like a vanilla cloud
                c.look.setRadius((float) (0.5 + (spec.radius() - 0.5) * age / CLOUD_GROW_TICKS));
            }
            if (age > 0 && age % CLOUD_LOOP_TICKS == 0 && c.end - now > 20) {
                c.look.getWorld().playSound(c.look, CLOUD_LOOP, SoundCategory.PLAYERS, 1f, 1f);
            }
            if (age % CLOUD_APPLY_EVERY == 0) applyCloud(c, spec);
        }
    }

    /** Effects to everyone in the cloud: within its radius around the centre, standing in its few blocks of height. */
    private void applyCloud(Cloud c, ItemDefinition.Cloud spec) {
        GameMatch m = matches.matchOf(c.thrower).orElse(null);
        MatchMember by = m == null ? null : m.member(c.thrower).orElse(null);
        if (by == null) return;
        Location centre = c.look.getLocation();
        double r = Math.min(spec.radius(), c.look.getRadius());
        boolean positive = c.def.polarity() == ItemEffect.Polarity.POSITIVE;
        Player source = Bukkit.getPlayer(c.thrower);
        Color color = Color.fromRGB(c.def.color().value());
        boolean any = false;
        for (MatchMember mm : m.members()) {
            Player t = Bukkit.getPlayer(mm.uuid());
            if (t == null || !t.getWorld().equals(centre.getWorld())) continue;
            if (!m.flow().participant(mm.uuid()).map(Participant::active).orElse(false)) continue;
            boolean self = mm.uuid().equals(c.thrower);
            if (!self && positive != (mm.team() == by.team())) continue;
            Location l = t.getLocation();
            double dx = l.getX() - centre.getX(), dz = l.getZ() - centre.getZ();
            if (dx * dx + dz * dz > r * r || l.getY() < centre.getY() - 0.5 || l.getY() > centre.getY() + 2.5) continue;
            Player by2 = source != null ? source : t;
            boolean first = c.reached.add(mm.uuid());
            Runnable apply = () -> CustomEffects.withItemColor(color, () -> {
                for (ItemEffect e : c.def.effects()) e.apply(t, by2);
            });
            if (first) apply.run();
            else CustomEffects.withSoundsMuted(apply);
            if (first) any = true;
        }
        if (any && !c.plinged && source != null) {
            c.plinged = true;
            source.playSound(source.getLocation(), Sound.ENTITY_ARROW_HIT_PLAYER, SoundCategory.PLAYERS, 1f, 1f);
        }
    }

    // ------------------------------------------------------------------ smoke

    private static ThrowableService instance;
    private static final String SMOKE_START = "tactical:throwable.smoke_start", SMOKE_LOOP = "tactical:throwable.smoke_loop",
            SMOKE_END = "tactical:throwable.smoke_end";
    private static final long SMOKE_LOOP_TICKS = 80, SMOKE_GROW_TICKS = 12, SMOKE_FADE_TICKS = 16;
    private static final float PUFF_SCALE = 1.7f;
    /** Fake barrier blocks of the shell are left out this close to a player inside, so they can walk out freely. */
    private static final double SHELL_GAP = 1.9;

    /**
     * A smoke sphere: puffs (the big dust sprite as flat item displays, facing the viewer, in the item's colour) only
     * on its surface, so the inside stays clear. Entering it gives the effects ONCE per player (not again on
     * re-entry). Players inside get invisible barrier blocks along the shell (sent to them only, never placed), so the
     * third-person camera stays inside the smoke; the ones right around them are left out so they can walk out.
     * Name tags are hidden between players on different sides of the smoke (see {@link #sameSmoke}).
     */
    private static final class Smoke {
        final ItemDefinition def;
        final UUID thrower;
        final Location centre;
        final double radius;
        final long start, end;
        final List<org.bukkit.entity.ItemDisplay> puffs = new ArrayList<>();
        final List<org.bukkit.block.Block> shell = new ArrayList<>();
        final java.util.Set<UUID> applied = new java.util.HashSet<>();
        final Map<UUID, java.util.Set<org.bukkit.block.Block>> sent = new HashMap<>();
        boolean plinged;

        Smoke(ItemDefinition def, UUID thrower, Location centre, double radius, long start, long end) {
            this.def = def;
            this.thrower = thrower;
            this.centre = centre;
            this.radius = radius;
            this.start = start;
            this.end = end;
        }

        boolean contains(Location l) {
            return l.getWorld().equals(centre.getWorld()) && l.distanceSquared(centre) < (radius - 0.25) * (radius - 0.25);
        }
    }

    private final List<Smoke> smokes = new ArrayList<>();
    /** The smoke each player is inside right now. */
    private final Map<UUID, Smoke> inside = new HashMap<>();

    /**
     * Whether two players are on the same side of every smoke: both outside all smoke, or inside the same one.
     * Name tags only show between such players.
     */
    public static boolean sameSmoke(UUID a, UUID b) {
        ThrowableService s = instance;
        return s == null || s.inside.get(a) == s.inside.get(b);
    }

    private void startSmoke(Location at, ItemDefinition d, UUID thrower) {
        World w = at.getWorld();
        ItemDefinition.Cloud spec = d.throwable().cloud();
        Location centre = at.clone();
        for (int i = 0; i < 4 && centre.getBlock().getRelative(org.bukkit.block.BlockFace.DOWN).isPassable(); i++) {
            centre.subtract(0, 1, 0);
        }
        centre.setY(Math.floor(centre.getY()) + 0.2);
        double r = spec.radius();
        Smoke sm = new Smoke(d, thrower, centre, r, now, now + spec.ticks());
        w.playSound(centre, SMOKE_START, SoundCategory.PLAYERS, 1.5f, 1f);
        w.playSound(centre, SMOKE_LOOP, SoundCategory.PLAYERS, 1f, 1f);
        // puffs: evenly spread over the sphere's surface above the floor
        ItemStack puff = new ItemStack(org.bukkit.Material.PAPER);
        puff.setData(DataComponentTypes.ITEM_MODEL, net.kyori.adventure.key.Key.key("tactical", "smoke_puff"));
        puff.setData(DataComponentTypes.CUSTOM_MODEL_DATA, CustomModelData.customModelData()
                .addColor(Color.fromRGB(d.color().value())).build());
        int total = (int) Math.round(4 * Math.PI * r * r * 1.1);
        double golden = Math.PI * (3 - Math.sqrt(5));
        List<Vector> offsets = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            double y = 1 - 2.0 * (i + 0.5) / total;
            if (y * r < -0.4) continue; // under the floor
            double ring = Math.sqrt(1 - y * y), a = golden * i;
            offsets.add(new Vector(Math.cos(a) * ring * r, y * r, Math.sin(a) * ring * r));
        }
        for (Vector off : offsets) {
            sm.puffs.add(w.spawn(centre, org.bukkit.entity.ItemDisplay.class, disp -> {
                disp.setItemStack(puff);
                disp.setBillboard(org.bukkit.entity.Display.Billboard.CENTER);
                disp.setBrightness(new org.bukkit.entity.Display.Brightness(15, 15));
                disp.setPersistent(false);
                disp.setViewRange(2f);
                disp.setTransformation(new Transformation(new org.joml.Vector3f(), new org.joml.AxisAngle4f(),
                        new org.joml.Vector3f(0.2f), new org.joml.AxisAngle4f()));
            }));
        }
        // spread out from the burst (once the clients know the displays)
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            for (int i = 0; i < sm.puffs.size(); i++) {
                org.bukkit.entity.ItemDisplay disp = sm.puffs.get(i);
                if (!disp.isValid()) continue;
                Vector off = offsets.get(i);
                disp.setInterpolationDelay(0);
                disp.setInterpolationDuration((int) SMOKE_GROW_TICKS);
                disp.setTransformation(new Transformation(new org.joml.Vector3f((float) off.getX(), (float) off.getY(), (float) off.getZ()),
                        new org.joml.AxisAngle4f(), new org.joml.Vector3f(PUFF_SCALE), new org.joml.AxisAngle4f()));
            }
        }, 2L);
        // the shell of fake barriers: air blocks within about a block of the sphere's surface, above the floor
        int ri = (int) Math.ceil(r + 1);
        for (int x = -ri; x <= ri; x++) {
            for (int y = 0; y <= ri; y++) {
                for (int z = -ri; z <= ri; z++) {
                    org.bukkit.block.Block b = w.getBlockAt(centre.getBlockX() + x, centre.getBlockY() + y, centre.getBlockZ() + z);
                    double dist = b.getLocation().add(0.5, 0.5, 0.5).distance(centre);
                    if (dist >= r - 0.6 && dist <= r + 0.6 && b.getType().isAir()) sm.shell.add(b);
                }
            }
        }
        smokes.add(sm);
    }

    private void tickSmokes() {
        Iterator<Smoke> it = smokes.iterator();
        while (it.hasNext()) {
            Smoke sm = it.next();
            if (now >= sm.end || matches.matchOf(sm.thrower).isEmpty()) {
                it.remove();
                endSmoke(sm, true);
                continue;
            }
            long age = now - sm.start;
            if (age > 0 && age % SMOKE_LOOP_TICKS == 0 && sm.end - now > 20) {
                sm.centre.getWorld().playSound(sm.centre, SMOKE_LOOP, SoundCategory.PLAYERS, 1f, 1f);
            }
            if (age < SMOKE_GROW_TICKS / 2) continue; // let it spread out first
            GameMatch m = matches.matchOf(sm.thrower).orElse(null);
            for (Player p : sm.centre.getWorld().getPlayers()) {
                boolean in = sm.contains(p.getLocation().add(0, 0.9, 0));
                if (in) inside.put(p.getUniqueId(), sm);
                else if (inside.get(p.getUniqueId()) == sm) inside.remove(p.getUniqueId());
                updateShell(sm, p, in);
                if (in && m != null) enterSmoke(sm, m, p);
            }
        }
    }

    /** Effects once per player per smoke (by the usual who-is-affected rules). */
    private void enterSmoke(Smoke sm, GameMatch m, Player p) {
        if (sm.applied.contains(p.getUniqueId())) return;
        MatchMember by = m.member(sm.thrower).orElse(null);
        MatchMember mm = m.member(p.getUniqueId()).orElse(null);
        if (by == null || mm == null || !m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false)) return;
        boolean self = p.getUniqueId().equals(sm.thrower);
        boolean positive = sm.def.polarity() == ItemEffect.Polarity.POSITIVE;
        if (!self && positive != (mm.team() == by.team())) return;
        sm.applied.add(p.getUniqueId());
        Player source = Bukkit.getPlayer(sm.thrower);
        Player by2 = source != null ? source : p;
        CustomEffects.withItemColor(Color.fromRGB(sm.def.color().value()), () -> {
            for (ItemEffect e : sm.def.effects()) e.apply(p, by2);
        });
        if (!sm.plinged && source != null) {
            sm.plinged = true;
            source.playSound(source.getLocation(), Sound.ENTITY_ARROW_HIT_PLAYER, SoundCategory.PLAYERS, 1f, 1f);
        }
    }

    /** Sends / takes back the fake barrier shell for one player (inside: all of it except right around them). */
    private void updateShell(Smoke sm, Player p, boolean in) {
        java.util.Set<org.bukkit.block.Block> had = sm.sent.getOrDefault(p.getUniqueId(), java.util.Set.of());
        java.util.Set<org.bukkit.block.Block> want = new java.util.HashSet<>();
        if (in && p.getGameMode() != org.bukkit.GameMode.SPECTATOR) {
            Location body = p.getLocation().add(0, 0.9, 0);
            for (org.bukkit.block.Block b : sm.shell) {
                if (b.getLocation().add(0.5, 0.5, 0.5).distanceSquared(body) > SHELL_GAP * SHELL_GAP && b.getType().isAir()) want.add(b);
            }
        }
        if (want.equals(had)) return;
        List<org.bukkit.block.BlockState> changes = new ArrayList<>();
        for (org.bukkit.block.Block b : had) if (!want.contains(b)) changes.add(b.getState());
        for (org.bukkit.block.Block b : want) {
            if (had.contains(b)) continue;
            org.bukkit.block.BlockState st = b.getState();
            st.setType(org.bukkit.Material.BARRIER);
            changes.add(st);
        }
        if (!changes.isEmpty()) p.sendBlockChanges(changes);
        if (want.isEmpty()) sm.sent.remove(p.getUniqueId());
        else sm.sent.put(p.getUniqueId(), want);
    }

    /** Takes the shells back, shrinks the puffs into the centre, plays the end sound. */
    private void endSmoke(Smoke sm, boolean animate) {
        for (Map.Entry<UUID, java.util.Set<org.bukkit.block.Block>> e : sm.sent.entrySet()) {
            Player p = Bukkit.getPlayer(e.getKey());
            if (p == null) continue;
            List<org.bukkit.block.BlockState> back = new ArrayList<>();
            for (org.bukkit.block.Block b : e.getValue()) back.add(b.getState());
            p.sendBlockChanges(back);
        }
        sm.sent.clear();
        inside.values().removeIf(x -> x == sm);
        stopSound(sm.centre.getWorld(), SMOKE_LOOP);
        if (!animate) {
            for (org.bukkit.entity.ItemDisplay d : sm.puffs) if (d.isValid()) d.remove();
            return;
        }
        sm.centre.getWorld().playSound(sm.centre, SMOKE_END, SoundCategory.PLAYERS, 1.5f, 1f);
        for (org.bukkit.entity.ItemDisplay d : sm.puffs) {
            if (!d.isValid()) continue;
            Transformation t = d.getTransformation();
            d.setInterpolationDelay(0);
            d.setInterpolationDuration((int) SMOKE_FADE_TICKS);
            d.setTransformation(new Transformation(t.getTranslation().mul(1.15f), t.getLeftRotation(),
                    new org.joml.Vector3f(0f), t.getRightRotation()));
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            for (org.bukkit.entity.ItemDisplay d : sm.puffs) if (d.isValid()) d.remove();
        }, SMOKE_FADE_TICKS + 1);
    }

    /** Free line from the burst to the player's eyes or feet. */
    private static boolean inSight(Location from, Player t) {
        for (Location to : new Location[]{t.getEyeLocation(), t.getLocation().add(0, 0.3, 0)}) {
            Vector dir = to.toVector().subtract(from.toVector());
            double len = dir.length();
            if (len < 0.01) return true;
            RayTraceResult hit = from.getWorld().rayTraceBlocks(from, dir.normalize(), len,
                    org.bukkit.FluidCollisionMode.NEVER, true);
            if (hit == null) return true;
        }
        return false;
    }

    /**
     * The lit (5 s) fuse is played as ten 0.5 s pieces, each on whatever carries the fuse at that moment (the player's
     * hand, the potion in the air, the potion on the ground), so the sound moves with the potion when thrown.
     */
    private static String piece(int n) {
        return "tactical:throwable.fuse_5s_" + n;
    }

    /** Piece 1-10 for this point of the fuse (spread over its length). */
    private static int pieceAt(long elapsed, long total) {
        return (int) Math.max(1, Math.min(10, 1 + elapsed * 10 / Math.max(1, total)));
    }

    /** A fuse sound following the potion (or the player holding it); quiet, fades with distance. */
    private static void fuse(org.bukkit.entity.Entity on, String sound) {
        if (on != null && on.isValid()) on.getWorld().playSound(on, sound, SoundCategory.PLAYERS, FUSE_VOLUME, 1f);
    }

    private static void stopSound(World w, String key) {
        for (Player p : w.getPlayers()) p.stopSound(key);
    }

    private GameMatch liveMatchOf(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m == null || m.flow().isPaused()) return null;
        if (m.state() != MatchState.ROUND_LIVE && m.state() != MatchState.BOMB_PLANTED) return null;
        return m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false) ? m : null;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        inside.remove(e.getPlayer().getUniqueId());
        for (Smoke sm : smokes) sm.sent.remove(e.getPlayer().getUniqueId());
        primed.remove(e.getPlayer().getUniqueId());
        primedPiece.remove(e.getPlayer().getUniqueId());
    }
}
