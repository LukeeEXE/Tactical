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
 *       in {@code radius} blocks (walls do not block it): opponents (and the thrower) for a negative item, teammates (and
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
    /** Ticks between two throws of a player. */
    private static final long THROW_COOLDOWN = 20;
    private final Map<UUID, Long> lastThrow = new HashMap<>();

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
        /** Lingering: bounced, bursts as soon as it lies on the ground (tick it bounced). */
        long landedCheckFrom = -1;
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

    private final SmokeVeil veil;

    ThrowableService(Plugin plugin, MatchService matches, ItemService items) {
        instance = this;
        this.plugin = plugin;
        this.veil = new SmokeVeil(plugin);
        this.matches = matches;
        this.items = items;
        beforeRoundEndReconcile = this::consumeDeployed;
    }

    void start() {
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        for (Player p : Bukkit.getOnlinePlayers()) veil.install(p);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        veil.install(e.getPlayer());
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
        for (Player p : Bukkit.getOnlinePlayers()) veil.uninstall(p);
    }

    // ------------------------------------------------------------------ input

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        if (dev.tactical.paper.arena.Defusing.is(p.getUniqueId()) && e.getItem() != null && items.definitionOf(e.getItem()).isPresent()) {
            e.setCancelled(true);
            dev.tactical.paper.arena.Defusing.blocks(p);
            return;
        }
        Action a = e.getAction();
        boolean left = a == Action.LEFT_CLICK_AIR || a == Action.LEFT_CLICK_BLOCK;
        ItemStack main = p.getInventory().getItemInMainHand();
        ItemStack item;
        int slot;
        if (e.getHand() == EquipmentSlot.OFF_HAND) {
            // right-click with the potion in the offhand, when the main hand holds no custom item of its own
            if (ItemService.mainHandHasPriority(main)) return; // the main-hand item is used, never the offhand potion
            item = e.getItem();
            slot = 40;
        } else if (left && main.getType().isAir()) {
            item = p.getInventory().getItemInOffHand(); // empty main hand: left-click lights the offhand potion
            slot = 40;
        } else {
            item = e.getItem();
            slot = p.getInventory().getHeldItemSlot();
        }
        ItemDefinition d = items.definitionOf(item).orElse(null);
        if (d == null || d.throwable() == null) return;
        e.setCancelled(true);
        if (TimedEffects.denyConstrained(p)) return; // constraining: no utility
        if (d.throwable().stationary() != null) { // placed: also before the round (buy phase and countdown)
            boolean right = a == Action.RIGHT_CLICK_AIR || a == Action.RIGHT_CLICK_BLOCK;
            Placed mine = deployed.get(p.getUniqueId());
            if (mine != null && d.throwable().stationary().detonatable()) { // the item is now its detonator
                if (!right) return;
                if (mine.def.id().equals(d.id())) detonate(p, mine);
                else dev.tactical.paper.hud.ActionBars.status(p, net.kyori.adventure.text.Component.text(
                        "You already have a detonatable potion placed", net.kyori.adventure.text.format.NamedTextColor.RED), 30);
                return;
            }
            if (right && placeMatchOf(p) != null) throwStationary(p, d, item);
            return;
        }
        if (left ? primeMatchOf(p) == null : liveMatchOf(p) == null) return; // lighting also works in the countdown
        if (left) {
            if (!d.throwable().primable() || primed.containsKey(p.getUniqueId())) return; // impact / lingering: no priming
            primed.put(p.getUniqueId(), new Primed(d, slot, now));
            primedPiece.put(p.getUniqueId(), 1);
            fuse(p, piece(1));
            setFrame(item, 1);
        } else if (a == Action.RIGHT_CLICK_AIR || a == Action.RIGHT_CLICK_BLOCK) {
            Long last = lastThrow.get(p.getUniqueId());
            if (last != null && now - last < THROW_COOLDOWN) return; // one throw per second
            throwFrom(p, d, item);
            lastThrow.put(p.getUniqueId(), now);
        }
    }

    private void throwFrom(Player p, ItemDefinition d, ItemStack item) {
        Primed pr = primed.get(p.getUniqueId());
        if (pr != null && !pr.def().equals(d)) pr = null; // a different potion than the lit one: the lit one keeps burning
        ItemStack look = item.clone();
        look.setAmount(1);
        Snowball ball = p.launchProjectile(Snowball.class, p.getLocation().getDirection().multiply(THROW_SPEED));
        if (!ball.isValid()) return; // launch cancelled (e.g. outside a live round): stays lit in the hand
        Integer heldPiece = null;
        if (pr != null) {
            primed.remove(p.getUniqueId());
            heldPiece = primedPiece.remove(p.getUniqueId());
        }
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
        if (e.getHitEntity() instanceof Player && l.def.polarity() == ItemEffect.Polarity.NEGATIVE) {
            e.setCancelled(true); // negative utility flies through players (it only stops on blocks)
            return;
        }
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
        if (l.def.throwable().burstsOnLanding()) { // lingering: no fuse, it bursts where it lands after this bounce
            l.landedCheckFrom = now + 3;
            return;
        }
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
            if (p == null || primeMatchOf(p) == null) {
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
        tickPulses();
        tickPlaced();
        tickDeployed();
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
            if (l.landedCheckFrom >= 0) {
                if (l.resting != null && now >= l.landedCheckFrom && (l.resting.isOnGround() || now - l.landedCheckFrom > 60)) {
                    li.remove();
                    l.remove();
                    explode(at, l.def, l.thrower);
                }
                continue;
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

    /** Healing from your own utility: a quarter as long on yourself, half as long again on teammates (shots: full). */
    private static final double HEAL_SELF = 0.25, HEAL_TEAM = 1.5; // healing yourself with utility: a quarter (shots: full)

    /** Applies an effect; healing (regeneration) lasts shorter on the thrower and longer on teammates. */
    private static void applyHealing(ItemEffect e, Player target, Player source, UUID thrower) {
        if (e instanceof HealItemEffect h) { // exact hearts for teammates; healing yourself with utility: a quarter
            h.heal(target, target.getUniqueId().equals(thrower) ? HEAL_SELF : 1.0);
            return;
        }
        if (e instanceof RegenerationItemEffect r) {
            r.heal(target, target.getUniqueId().equals(thrower) ? HEAL_SELF : 1.0);
            return;
        }
        if (e instanceof PotionItemEffect pe && org.bukkit.potion.PotionEffectType.REGENERATION.equals(pe.effect())) {
            pe.apply(target, source, target.getUniqueId().equals(thrower) ? HEAL_SELF : HEAL_TEAM);
        } else {
            e.apply(target, source);
        }
    }

    /** Half the angle of view that counts as "looking at" a flash burst (degrees). */
    private static final double FLASH_VIEW_ANGLE = 60;

    /**
     * Whether any part of a burst sphere is in view: its centre or one of 14 points on its surface (axes and
     * diagonals) within the view cone, in range, with nothing in between.
     */
    static boolean looksAtSphere(Player p, Location at, double r, double range) {
        if (looksAt(p, at, range)) return true;
        double s = r * 0.9, dgl = s / Math.sqrt(3);
        double[][] pts = {{s, 0, 0}, {-s, 0, 0}, {0, s, 0}, {0, -s, 0}, {0, 0, s}, {0, 0, -s},
                {dgl, dgl, dgl}, {dgl, dgl, -dgl}, {dgl, -dgl, dgl}, {dgl, -dgl, -dgl},
                {-dgl, dgl, dgl}, {-dgl, dgl, -dgl}, {-dgl, -dgl, dgl}, {-dgl, -dgl, -dgl}};
        for (double[] o : pts) if (looksAt(p, at.clone().add(o[0], o[1], o[2]), range)) return true;
        return false;
    }

    /** Within {@code range}, the point within the view cone and no block between the eyes and the point. */
    static boolean looksAt(Player p, Location at, double range) {
        Location eye = p.getEyeLocation();
        Vector to = at.toVector().subtract(eye.toVector());
        double dist = to.length();
        if (dist > range) return false;
        if (dist < 0.5) return true;
        if (Math.toDegrees(eye.getDirection().angle(to)) > FLASH_VIEW_ANGLE) return false;
        return at.getWorld().rayTraceBlocks(eye, to.clone().normalize(), dist - 0.3,
                org.bukkit.FluidCollisionMode.NEVER, true) == null;
    }

    private void explode(Location at, ItemDefinition d, UUID thrower) {
        explode(at, d, thrower, d.throwable().intensity());
        int pulses = d.throwable().pulses();
        for (int i = 1; i < pulses; i++) this.pulses.add(new Pulse(at.clone(), d, thrower, now + (long) i * d.throwable().pulseEvery()));
    }

    // ------------------------------------------------------------------ pulsing potions

    private record Pulse(Location at, ItemDefinition def, UUID thrower, long when) {
    }

    private final List<Pulse> pulses = new ArrayList<>();

    private void tickPulses() {
        Iterator<Pulse> it = pulses.iterator();
        List<Pulse> due = new ArrayList<>();
        while (it.hasNext()) {
            Pulse p = it.next();
            GameMatch m = matches.matchOf(p.thrower()).orElse(null);
            if (m == null || !m.state().isRoundActive()) {
                it.remove();
                continue;
            }
            if (p.when() <= now) {
                it.remove();
                due.add(p);
            }
        }
        for (Pulse p : due) explode(p.at(), p.def(), p.thrower(), p.def().throwable().intensity());
    }

    // ------------------------------------------------------------------ stationary potions

    private static final class Placed {
        final ItemDefinition def;
        final UUID thrower;
        final org.bukkit.entity.ItemDisplay display;
        final org.bukkit.entity.Interaction hitbox;
        final ItemStack original; // given back when picked up before the round
        long goesOffAt = -1;
        int critHits; // two critical hits break it
        /** Players it is drawn for right now. */
        final java.util.Set<UUID> shownTo = new java.util.HashSet<>();
        /** Detonatable: detonations left (0 for a stationary potion); its owner's item was used up already. */
        int charges;
        boolean consumed;

        boolean detonatable() {
            return def.throwable().stationary().detonatable();
        }

        Placed(ItemDefinition def, UUID thrower, org.bukkit.entity.ItemDisplay display, org.bukkit.entity.Interaction hitbox, ItemStack original) {
            this.def = def;
            this.thrower = thrower;
            this.display = display;
            this.hitbox = hitbox;
            this.original = original;
        }

        void remove() {
            if (display.isValid()) display.remove();
            if (hitbox.isValid()) hitbox.remove();
        }

        Location centre() {
            return display.getLocation().add(0, -0.25, 0); // the bottle's middle (model y 0..8 above the block)
        }
    }

    private final List<Placed> placed = new ArrayList<>();

    // ------------------------------------------------------------------ stationary: thrown, placed where it lands

    /** Stationary / detonatable potions in the air: the projectile -> who threw it, what, and the item as it was. */
    private record Toss(UUID thrower, ItemDefinition def, ItemStack item) {
    }

    private final Map<UUID, Toss> tosses = new HashMap<>();
    /** Lets the arena allow this projectile before the round goes live (stationary potions are placed in the buy phase). */
    public static final org.bukkit.NamespacedKey STATIONARY_TOSS = new org.bukkit.NamespacedKey("tactical", "stationary_toss");

    /** A gentle lob (a throwable potion flies at {@link #THROW_SPEED}): it lands a few blocks away. */
    private static final double STATIONARY_THROW_SPEED = 0.6;

    /** Right-click: thrown like a splash potion; it is placed where it comes down ({@link #onTossLanded}). */
    private void throwStationary(Player p, ItemDefinition d, ItemStack item) {
        Long last = lastThrow.get(p.getUniqueId());
        if (last != null && now - last < THROW_COOLDOWN) return;
        boolean detonatable = d.throwable().stationary().detonatable();
        if (detonatable && tosses.values().stream().anyMatch(t -> t.thrower().equals(p.getUniqueId())
                && t.def().throwable().stationary().detonatable())) return; // one detonatable at a time, also in the air
        ItemStack look = item.clone();
        look.setAmount(1);
        Snowball ball = p.launchProjectile(Snowball.class, p.getLocation().getDirection().multiply(STATIONARY_THROW_SPEED),
                b -> b.getPersistentDataContainer().set(STATIONARY_TOSS, org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1));
        if (!ball.isValid()) return;
        ball.setItem(look);
        tosses.put(ball.getUniqueId(), new Toss(p.getUniqueId(), d, look.clone()));
        lastThrow.put(p.getUniqueId(), now);
        if (!detonatable) item.setAmount(item.getAmount() - 1); // a detonatable stays in the hand as its detonator
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_SNOWBALL_THROW, SoundCategory.PLAYERS, 0.7f, 0.8f);
    }

    /**
     * A thrown stationary potion came down: placed on the block it landed on; hitting a wall, a ceiling or a player
     * it drops straight down onto the ground below (up to 8 blocks). No ground, or no longer allowed: it is given back.
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onTossLanded(ProjectileHitEvent e) {
        Toss t = tosses.remove(e.getEntity().getUniqueId());
        if (t == null) return;
        e.setCancelled(true);
        e.getEntity().remove();
        Player p = Bukkit.getPlayer(t.thrower());
        if (p == null) return;
        Location hit = e.getHitBlock() != null && e.getHitBlockFace() == org.bukkit.block.BlockFace.UP
                ? e.getHitBlock().getRelative(org.bukkit.block.BlockFace.UP).getLocation().add(0.5, 0.1, 0.5)
                : e.getEntity().getLocation();
        if (e.getHitBlock() != null && e.getHitBlockFace() != null && e.getHitBlockFace() != org.bukkit.block.BlockFace.UP) {
            hit = e.getHitBlock().getRelative(e.getHitBlockFace()).getLocation().add(0.5, 0.5, 0.5); // off the wall
        }
        org.bukkit.block.Block spot = hit.getBlock();
        for (int i = 0; i < 8 && spot.isPassable() && spot.getRelative(org.bukkit.block.BlockFace.DOWN).isPassable(); i++) {
            spot = spot.getRelative(org.bukkit.block.BlockFace.DOWN);
        }
        Location at = placeSpot(spot);
        if (at == null || placeMatchOf(p) == null) { // nowhere to stand: back in the inventory
            if (!t.def().throwable().stationary().detonatable()) p.getInventory().addItem(t.item()).values()
                    .forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
            return;
        }
        placeAt(p, t.def(), t.item(), at, false);
    }

    /** Where a potion stands in this (passable) block: on the real top of the block under it; null without ground. */
    private static Location placeSpot(org.bukkit.block.Block spot) {
        if (!spot.isPassable()) return null;
        org.bukkit.block.Block below = spot.getRelative(org.bukkit.block.BlockFace.DOWN);
        if (below.isPassable()) return null; // needs ground under it
        // stands on the real top of the block under it (half slabs, stairs, carpets...), not on the block grid
        double surface = dev.tactical.paper.arena.BombController.topAt(below, 0.5, 0.5);
        return spot.getLocation().add(0.5, surface >= 0 ? surface - 1.0 : 0, 0.5);
    }

    /**
     * Places a stationary / detonatable potion at {@code at}. {@code fromHand}: it arcs there from the player's hand
     * (and the held item is used up); otherwise (thrown, already flew there) it just settles.
     */
    private void placeAt(Player p, ItemDefinition d, ItemStack item, Location at, boolean fromHand) {
        ItemStack look = item.clone();
        look.setAmount(1);
        ItemStack original = look.clone();
        boolean detonatable = d.throwable().stationary().detonatable();
        look.setData(DataComponentTypes.ITEM_MODEL, net.kyori.adventure.key.Key.key("tactical",
                detonatable ? "detonatable_placed" : "stationary_placed")); // the placed 3D model, tinted
        Location spawnAt = at.clone().add(0, 0.5, 0); // the model's floor (y 0) sits on the block below
        spawnAt.setYaw(0); // turned by the transformation instead, so the throw offsets below are in world axes
        float yaw = (float) Math.toRadians(ThreadLocalRandom.current().nextFloat() * 360f);
        // thrown from the player's hand: starts there (as an offset from where it lands), arcs up, lands spinning
        Location hand = p.getEyeLocation().add(p.getLocation().getDirection().multiply(0.6)).add(0, -0.45, 0);
        org.joml.Vector3f start = fromHand ? new org.joml.Vector3f((float) (hand.getX() - spawnAt.getX()), (float) (hand.getY() - spawnAt.getY()),
                (float) (hand.getZ() - spawnAt.getZ())) : new org.joml.Vector3f(0, 0.4f, 0);
        float lift = fromHand ? 0.5f + Math.min(1.5f, start.length() * 0.15f) : 0.25f;
        org.joml.Vector3f mid = new org.joml.Vector3f(start).mul(0.5f).add(0, lift, 0);
        TextColorHolder team = new TextColorHolder(teamColor(p));
        org.bukkit.entity.ItemDisplay display = at.getWorld().spawn(spawnAt, org.bukkit.entity.ItemDisplay.class, e -> {
            e.setItemStack(look);
            e.setPersistent(false);
            e.setTransformation(new org.bukkit.util.Transformation(start, new org.joml.Quaternionf().rotateY(yaw),
                    new org.joml.Vector3f(0.7f, 0.7f, 0.7f), new org.joml.Quaternionf()));
            e.setInvisible(true); // no F3+B hitbox (displays still render)
            e.setVisibleByDefault(false); // only drawn for players near it (see updateVisibility)
            if (team.color() != null) e.setGlowColorOverride(team.color()); // the glow (only the owner's team sees it) in their team colour
        });
        org.bukkit.entity.Interaction hitbox = at.getWorld().spawn(at, org.bukkit.entity.Interaction.class, h -> {
            h.setInteractionWidth(0.6f);
            h.setInteractionHeight(0.6f);
            h.setPersistent(false);
            h.setVisibleByDefault(false);
        });
        Placed pl = new Placed(d, p.getUniqueId(), display, hitbox, original);
        placed.add(pl);
        updateVisibility(pl);
        if (detonatable) {
            pl.charges = d.throwable().stationary().charges();
            deployed.put(p.getUniqueId(), pl);
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> { // up the arc
            if (!display.isValid()) return;
            display.setInterpolationDelay(0);
            display.setInterpolationDuration(4);
            display.setTransformation(new org.bukkit.util.Transformation(mid, new org.joml.Quaternionf().rotateY(yaw), // upright: no flip
                    new org.joml.Vector3f(0.85f, 0.85f, 0.85f), new org.joml.Quaternionf()));
        }, 2L);
        Bukkit.getScheduler().runTaskLater(plugin, () -> { // down onto the block, upright
            if (!display.isValid()) return;
            display.setInterpolationDelay(0);
            display.setInterpolationDuration(4);
            display.setTransformation(new org.bukkit.util.Transformation(new org.joml.Vector3f(), new org.joml.Quaternionf().rotateY(yaw),
                    new org.joml.Vector3f(1, 1, 1), new org.joml.Quaternionf()));
        }, 6L);
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (display.isValid()) display.getWorld().playSound(display.getLocation(), Sound.BLOCK_GLASS_HIT, SoundCategory.PLAYERS, 0.9f, 1.3f);
        }, 10L);
        if (fromHand && !detonatable) item.setAmount(item.getAmount() - 1); // a detonatable stays in the hand as its detonator
        if (fromHand) p.getWorld().playSound(p.getLocation(), Sound.ENTITY_SNOWBALL_THROW, SoundCategory.PLAYERS, 0.7f, 0.8f);
    }

    // ------------------------------------------------------------------ detonatable potions

    /** Owner -> their placed detonatable potion (one at a time). */
    private final Map<UUID, Placed> deployed = new HashMap<>();

    /** Revive bursts: brings back the nearest dead teammate of the thrower whose death spot is in the radius. */
    @FunctionalInterface
    public interface Reviver {
        List<Player> revive(Location at, double radius, UUID thrower);
    }

    public static volatile Reviver reviver = (at, r, t) -> List.of();

    /** Called for each survivor just before the shop reconciles at round end: a placed detonatable's item is used up. */
    public static volatile java.util.function.Consumer<Player> beforeRoundEndReconcile = p -> { };

    private void consumeDeployed(Player p) {
        Placed pl = deployed.get(p.getUniqueId());
        if (pl != null) endDeployment(pl);
    }

    /** The detonatable is gone (used, broken, round over): its owner's item is used up, the XP bar is theirs again. */
    private void endDeployment(Placed pl) {
        if (!pl.detonatable()) return;
        deployed.remove(pl.thrower, pl);
        Player p = Bukkit.getPlayer(pl.thrower);
        if (p == null) return;
        restoreXp(p);
        if (pl.consumed) return;
        pl.consumed = true;
        org.bukkit.inventory.PlayerInventory inv = p.getInventory();
        for (int s = 0; s <= 40; s++) {
            ItemStack it = inv.getItem(s);
            if (it == null || !items.definitionOf(it).map(x -> x.id().equals(pl.def.id())).orElse(false)) continue;
            it.setAmount(it.getAmount() - 1);
            inv.setItem(s, it.getAmount() > 0 ? it : null);
            break;
        }
        p.setCooldown(ItemService.detonateGroup(pl.def), 0);
    }

    private static void restoreXp(Player p) {
        if (!TimedEffects.recalling(p.getUniqueId())) p.sendExperienceChange(p.getExp(), p.getLevel());
    }

    private static boolean recalls(ItemDefinition d) {
        for (ItemEffect e : d.effects()) if (e instanceof TimedEffect te && te.kind() == TimedEffect.Kind.RECALLING) return true;
        return false;
    }

    /**
     * The owner sets their detonatable off: it bursts where it stands (a recalling one teleports them to it instead).
     * After the first detonation the item waits its cooldown; the last one uses it up.
     */
    private void detonate(Player p, Placed pl) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m == null || !m.state().isRoundActive() || m.flow().isPaused()) {
            dev.tactical.paper.hud.ActionBars.status(p, net.kyori.adventure.text.Component.text(
                    "It can be set off once the round has started", net.kyori.adventure.text.format.NamedTextColor.RED), 30);
            return;
        }
        if (!m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false)) return;
        net.kyori.adventure.key.Key group = ItemService.detonateGroup(pl.def);
        if (p.getCooldown(group) > 0) return; // still waiting (the item shows its cooldown)
        if (!pl.display.isValid()) return;
        pl.charges--;
        Location c = pl.centre();
        if (recalls(pl.def)) { // straight to it
            Location to = pl.hitbox.getLocation().clone();
            to.setYaw(p.getLocation().getYaw());
            to.setPitch(p.getLocation().getPitch());
            p.getWorld().playSound(p.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.PLAYERS, 1f, 0.8f);
            p.setFallDistance(0);
            p.teleport(to);
            p.getWorld().playSound(to, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.PLAYERS, 1f, 1.2f);
            c.getWorld().spawnParticle(org.bukkit.Particle.PORTAL, c, 30, 0.3, 0.4, 0.3, 0.4);
        } else {
            explode(c, pl.def, pl.thrower);
        }
        if (pl.charges <= 0) {
            placed.remove(pl);
            pl.remove();
            endDeployment(pl);
        } else {
            p.setCooldown(group, Math.max(1, pl.def.throwable().stationary().detonateCooldownTicks()));
            pl.display.getWorld().playSound(c, "tactical:effect.proximity_double_bleep", SoundCategory.PLAYERS, 0.8f, 0.8f);
        }
    }

    /**
     * The owner's XP bar shows their placed detonatable: the level number is the charges left, the bar fills up while
     * the item cools down (full = ready). A recall countdown keeps the bar while it runs.
     */
    private void tickDeployed() {
        if (now % 2 != 0) return;
        for (Map.Entry<UUID, Placed> en : List.copyOf(deployed.entrySet())) {
            Player p = Bukkit.getPlayer(en.getKey());
            if (p == null) {
                deployed.remove(en.getKey());
                continue;
            }
            if (TimedEffects.recalling(p.getUniqueId())) continue;
            Placed pl = en.getValue();
            int total = Math.max(1, pl.def.throwable().stationary().detonateCooldownTicks());
            int left = p.getCooldown(ItemService.detonateGroup(pl.def));
            float bar = left > 0 ? Math.max(0f, Math.min(1f, 1f - left / (float) total)) : 1f;
            p.sendExperienceChange(bar, pl.charges);
        }
    }

    /** The owner and their teammates (by original team), who always see a placed potion, glowing. */
    private java.util.Set<UUID> allies(Placed pl) {
        java.util.Set<UUID> out = new java.util.HashSet<>();
        out.add(pl.thrower);
        GameMatch m = matches.matchOf(pl.thrower).orElse(null);
        MatchMember by = m == null ? null : m.member(pl.thrower).orElse(null);
        if (by != null) for (MatchMember mm : m.members()) if (mm.team() == by.team()) out.add(mm.uuid());
        return out;
    }

    /** Placed potions are only drawn for players within this many blocks (the owner's team always sees them). */
    static final double PLACED_VIEW_RANGE = 15;

    /** Shows the placed potion to the owner's team and to players within {@link #PLACED_VIEW_RANGE}; hides it from the rest. */
    private void updateVisibility(Placed pl) {
        if (!pl.display.isValid()) return;
        Location c = pl.centre();
        double r2 = PLACED_VIEW_RANGE * PLACED_VIEW_RANGE;
        java.util.Set<UUID> allies = allies(pl);
        for (Player v : c.getWorld().getPlayers()) {
            boolean see = allies.contains(v.getUniqueId()) || v.getLocation().distanceSquared(c) <= r2;
            if (see && pl.shownTo.add(v.getUniqueId())) {
                v.showEntity(plugin, pl.display);
                v.showEntity(plugin, pl.hitbox);
            } else if (!see && pl.shownTo.remove(v.getUniqueId())) {
                v.hideEntity(plugin, pl.display);
                v.hideEntity(plugin, pl.hitbox);
            }
        }
        pl.shownTo.removeIf(id -> { // left the world / logged out
            Player v = Bukkit.getPlayer(id);
            return v == null || !v.getWorld().equals(c.getWorld());
        });
    }

    private void tickPlaced() {
        if (now % 4 == 0) for (Placed pl : placed) updateVisibility(pl);
        Iterator<Placed> it = placed.iterator();
        List<Placed> burst = new ArrayList<>();
        while (it.hasNext()) {
            Placed pl = it.next();
            GameMatch m = matches.matchOf(pl.thrower).orElse(null);
            if (m == null || !placeable(m.state()) || !pl.display.isValid()) { // round over: gone
                pl.remove();
                it.remove();
                endDeployment(pl);
                continue;
            }
            if (!m.state().isRoundActive() || m.flow().isPaused()) continue; // before the round: it waits
            if (hitByFullArrow(pl)) { // one fully drawn arrow breaks it
                it.remove();
                shatter(pl);
                endDeployment(pl);
                continue;
            }
            if (pl.detonatable()) continue; // only its owner sets it off
            if (pl.goesOffAt >= 0) {
                if (now == pl.goesOffAt - pl.def.throwable().stationary().warningTicks() + 4) beep(pl); // the second bleep
                if (now >= pl.goesOffAt) {
                    it.remove();
                    burst.add(pl);
                }
                continue;
            }
            if (triggered(m, pl)) {
                pl.goesOffAt = now + pl.def.throwable().stationary().warningTicks();
                beep(pl);
            }
        }
        for (Placed pl : burst) {
            Location c = pl.centre();
            pl.remove();
            explode(c, pl.def, pl.thrower);
        }
    }

    /** A fully drawn (critical) arrow inside its hitbox: the arrow is used up. */
    private static boolean hitByFullArrow(Placed pl) {
        org.bukkit.util.BoundingBox box = pl.hitbox.getBoundingBox().expand(0.15);
        for (org.bukkit.entity.AbstractArrow a : pl.display.getWorld().getNearbyEntitiesByType(org.bukkit.entity.AbstractArrow.class,
                pl.hitbox.getLocation(), 5.0)) {
            if (a.isInBlock() || !a.isCritical()) continue;
            Vector v = a.getVelocity();
            // fast arrows move up to ~4 blocks a tick: test the path of the next tick, not just where it is now
            boolean hits = box.overlaps(a.getBoundingBox()) || v.lengthSquared() > 1e-6
                    && box.rayTrace(a.getLocation().toVector(), v.clone().normalize(), v.length()) != null;
            if (!hits) continue;
            a.remove();
            return true;
        }
        return false;
    }

    /** Broken: gone without going off. */
    private static void shatter(Placed pl) {
        Location c = pl.centre();
        pl.remove();
        c.getWorld().playSound(c, Sound.BLOCK_GLASS_BREAK, SoundCategory.PLAYERS, 1f, 1.1f);
        c.getWorld().spawnParticle(org.bukkit.Particle.ITEM, c, 12, 0.15, 0.15, 0.15, 0.05, pl.original);
    }

    /** A real critical hit: falling, not on the ground / climbing / in water, not sprinting, fully charged. */
    private static boolean critical(Player p) {
        return p.getFallDistance() > 0 && !p.isOnGround() && !p.isClimbing() && !p.isInWater() && !p.isSprinting()
                && !p.isInsideVehicle() && p.getAttackCooldown() >= 0.9f;
    }

    private static void beep(Placed pl) {
        pl.display.getWorld().playSound(pl.centre(), "tactical:effect.proximity_double_bleep", SoundCategory.PLAYERS, 1.2f, 1f);
    }

    private record TextColorHolder(Color color) {
    }

    private Color teamColor(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        MatchMember mm = m == null ? null : m.member(p.getUniqueId()).orElse(null);
        if (mm == null) return null;
        net.kyori.adventure.text.format.TextColor c = dev.tactical.paper.hud.TeamStyle.color(mm.team());
        return Color.fromRGB(c.value());
    }

    /** States a stationary potion may be placed in (and stays placed): the buy phase, the countdown and the round. */
    private static boolean placeable(MatchState s) {
        return s == MatchState.BUY_PHASE || s == MatchState.ROUND_STARTING || s == MatchState.ROUND_LIVE || s == MatchState.BOMB_PLANTED;
    }

    private GameMatch placeMatchOf(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m == null || m.flow().isPaused() || !placeable(m.state())) return null;
        return m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false) ? m : null;
    }

    /** Before the round goes live, the player who placed a stationary potion takes it back with a left-click. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPickUpPlaced(io.papermc.paper.event.player.PrePlayerAttackEntityEvent e) {
        Placed pl = null;
        for (Placed x : placed) if (x.hitbox.equals(e.getAttacked()) || x.display.equals(e.getAttacked())) pl = x;
        if (pl == null) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m == null) return;
        if (m.state().isRoundActive()) { // in the round: two critical hits (anyone) break it
            if (!critical(p)) {
                p.getWorld().playSound(pl.centre(), Sound.BLOCK_GLASS_HIT, SoundCategory.PLAYERS, 0.6f, 1.6f);
                return;
            }
            if (++pl.critHits >= 2) {
                placed.remove(pl);
                shatter(pl);
                endDeployment(pl);
            } else {
                p.getWorld().playSound(pl.centre(), Sound.BLOCK_GLASS_HIT, SoundCategory.PLAYERS, 1f, 0.9f);
                p.getWorld().spawnParticle(org.bukkit.Particle.CRIT, pl.centre(), 6, 0.15, 0.15, 0.15, 0.1);
            }
            return;
        }
        if (!p.getUniqueId().equals(pl.thrower)) return;
        if (m.state() != MatchState.BUY_PHASE && m.state() != MatchState.ROUND_STARTING) {
            dev.tactical.paper.hud.ActionBars.status(p, net.kyori.adventure.text.Component.text("It cannot be picked up once the round has started",
                    net.kyori.adventure.text.format.NamedTextColor.RED), 30);
            return;
        }
        placed.remove(pl);
        pl.remove();
        if (pl.detonatable()) { // never used up: it is simply not placed any more
            deployed.remove(pl.thrower, pl);
            restoreXp(p);
        } else {
            p.getInventory().addItem(pl.original.clone()).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
        }
        p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.8f, 1.2f);
    }

    /**
     * A player it affects, alive, not crouching, within the trigger radius and in sight: an opponent for a negative
     * potion, a teammate (or the owner) for a positive one.
     */
    private boolean triggered(GameMatch m, Placed pl) {
        MatchMember by = m.member(pl.thrower).orElse(null);
        if (by == null) return false;
        boolean positive = pl.def.polarity() == ItemEffect.Polarity.POSITIVE;
        Location c = pl.centre();
        double r = pl.def.throwable().stationary().triggerRadius();
        for (MatchMember mm : m.members()) {
            boolean teammate = mm.team() == by.team(), owner = mm.uuid().equals(pl.thrower);
            // negative: an opponent sets it off; positive: a teammate (or its owner) does
            if (positive ? !teammate : (teammate || owner)) continue;
            Player t = Bukkit.getPlayer(mm.uuid());
            if (t == null || !t.getWorld().equals(c.getWorld()) || t.isSneaking()) continue;
            if (!m.flow().participant(mm.uuid()).map(Participant::active).orElse(false)) continue;
            Location body = t.getLocation().add(0, 0.9, 0);
            double dist = body.distance(c);
            if (dist > r) continue;
            Vector dir = body.toVector().subtract(c.toVector());
            if (dist < 0.3 || c.getWorld().rayTraceBlocks(c, dir.normalize(), dist, org.bukkit.FluidCollisionMode.NEVER, true) == null) {
                return true; // walls in between: it does not go off
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ burst falloff

    /** The centre 3x3 (1.5 blocks around the burst) gets 100%, the edge of the radius 66%, linear in between. */
    static final double FALLOFF_EDGE = 0.66;

    static double falloff(double dist, double radius) {
        if (dist <= 1.5 || radius <= 1.5) return 1.0;
        return Math.max(FALLOFF_EDGE, 1.0 - (1 - FALLOFF_EDGE) * Math.min(1.0, (dist - 1.5) / (radius - 1.5)));
    }

    /** Applies an effect at {@code factor} of its strength: shorter effects (healing also by self / team rules). */
    private static void applyScaled(ItemEffect e, Player target, Player source, UUID thrower, double factor) {
        if (factor >= 0.999) {
            applyHealing(e, target, source, thrower);
            return;
        }
        switch (e) {
            case PotionItemEffect pe -> {
                double heal = org.bukkit.potion.PotionEffectType.REGENERATION.equals(pe.effect())
                        ? (target.getUniqueId().equals(thrower) ? HEAL_SELF : HEAL_TEAM) : 1.0;
                pe.apply(target, source, heal * factor);
            }
            case FlashItemEffect f -> f.applyFor(target, Math.max(10, (int) Math.round(f.durationTicks() * factor)));
            case HealItemEffect h -> h.heal(target, (target.getUniqueId().equals(thrower) ? HEAL_SELF : 1.0) * factor);
            case RegenerationItemEffect r -> r.heal(target, (target.getUniqueId().equals(thrower) ? HEAL_SELF : 1.0) * factor);
            case TimedEffect te when te.durationTicks() > 0 && te.kind() != TimedEffect.Kind.REVEALING && TimedEffects.get() != null ->
                    TimedEffects.get().apply(te.kind(), target, source, Math.max(1, (int) Math.round(te.durationTicks() * factor)));
            default -> e.apply(target, source);
        }
    }

    private void explode(Location at, ItemDefinition d, UUID thrower, double intensity) {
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
        List<Player> affected = new ArrayList<>();
        if (d.effects().stream().anyMatch(e -> e instanceof ReviveItemEffect)) { // a dead teammate's spot in the burst
            List<Player> back = reviver.revive(at, r, thrower);
            affected.addAll(back);
            hit += back.size();
        }
        // revealing (the glowing throwable): opponents around the burst and not behind blocks glow for the thrower's team
        for (ItemEffect e : d.effects()) {
            if (e instanceof TimedEffect te && te.kind() == TimedEffect.Kind.REVEALING && source != null && TimedEffects.get() != null) {
                hit += TimedEffects.get().reveal(at, source, te.radius());
            }
        }
        TimedEffects.burstAt = at; // tethering pulls towards the centre of the burst
        boolean onlyReveal = d.effects().stream().allMatch(e -> e instanceof TimedEffect te && te.kind() == TimedEffect.Kind.REVEALING
                || e instanceof ReviveItemEffect); // (a revive burst does nothing to living players)
        for (MatchMember mm : onlyReveal ? List.<MatchMember>of() : m.members()) {
            Player t = Bukkit.getPlayer(mm.uuid());
            if (t == null || !t.getWorld().equals(w)) continue;
            if (!m.flow().participant(mm.uuid()).map(Participant::active).orElse(false)) continue;
            boolean teammate = mm.team() == by.team();
            boolean self = mm.uuid().equals(thrower);
            // a cleansing burst also strips opponents in it of every positive effect (their negative ones stay)
            if (!teammate && !self && positive && d.effects().stream().anyMatch(x -> x instanceof CleanseItemEffect)
                    && t.getLocation().add(0, 0.9, 0).distance(at) <= r + 0.3) {
                CustomEffects.stripPositive(t);
                CustomEffects.playEffectSound(t, "cleansing");
                hit++;
                affected.add(t);
            }
            // positive: teammates and the thrower; negative: opponents and the thrower (never teammates)
            if (!self && positive != teammate) continue;
            Location body = t.getLocation().add(0, 0.9, 0);
            boolean inRadius = body.distance(at) <= r + 0.3; // everyone in the radius, walls or not
            // a flash blinds whoever is inside the burst or LOOKS at any part of its sphere (in range, nothing in between)
            boolean sees = d.effects().stream().anyMatch(x -> x instanceof FlashItemEffect)
                    && (t.getEyeLocation().distance(at) <= r || looksAtSphere(t, at, r, Math.max(16, r * 3)));
            if (!inRadius && !sees) continue;
            Player by2 = source != null ? source : t;
            // falloff: 100% in the centre 3x3, down to 66% at the edge (a flash seen from outside the radius: 66%)
            double factor = intensity * falloff(Math.min(body.distance(at), r), r);
            CustomEffects.withItemColor(c, () -> {
                for (ItemEffect e : d.effects()) {
                    if (e instanceof TimedEffect te && te.kind() == TimedEffect.Kind.REVEALING) continue; // done above
                    if (e instanceof FlashItemEffect ? sees : inRadius) applyScaled(e, t, by2, thrower, factor);
                }
            });
            hit++;
            affected.add(t);
        }
        TimedEffects.burstAt = null;
        if (source != null) {
            // one "pling" for the thrower, however many players it hit, and how many it affected on the action bar
            if (hit > 0) source.playSound(source.getLocation(), Sound.ENTITY_ARROW_HIT_PLAYER, SoundCategory.PLAYERS, 1f, 1f);
            dev.tactical.paper.hud.ActionBars.status(source, net.kyori.adventure.text.Component.text()
                    .append(net.kyori.adventure.text.Component.text(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                            .serialize(net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(d.name())) + ": ", net.kyori.adventure.text.format.NamedTextColor.GRAY))
                    .append(net.kyori.adventure.text.Component.text(hit + (hit == 1 ? " player" : " players") + " affected",
                            hit > 0 ? net.kyori.adventure.text.format.NamedTextColor.GREEN : net.kyori.adventure.text.format.NamedTextColor.RED))
                    .append(affectedHeads(affected))
                    .build(), 50);
        }
    }

    /** The heads of the players a burst affected (up to 10), for the thrower's action bar. */
    static net.kyori.adventure.text.Component affectedHeads(List<Player> affected) {
        if (affected.isEmpty()) return net.kyori.adventure.text.Component.empty();
        var b = net.kyori.adventure.text.Component.text().append(net.kyori.adventure.text.Component.text(" "));
        int n = 0;
        for (Player t : affected) {
            if (n++ == 10) {
                b.append(net.kyori.adventure.text.Component.text(" +" + (affected.size() - 10), net.kyori.adventure.text.format.NamedTextColor.GRAY));
                break;
            }
            b.append(net.kyori.adventure.text.Component.text(" ")).append(dev.tactical.paper.hud.Heads.text(t.getUniqueId(), t.getName()));
        }
        return b.build();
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
    private static final long CLOUD_LOOP_TICKS = 80, CLOUD_APPLY_EVERY = 20;
    private static final int CLOUD_WAIT_TICKS = 10; // vanilla lingering clouds wait half a second before working

    /**
     * A lingering cloud: a plain vanilla area-effect cloud (its look, size, wait time, duration and who stands in it are
     * all vanilla), in the item's colour. Whenever the cloud would apply its effect, the plugin takes over: vanilla
     * applies nothing, and players allowed by the usual who-is-affected rules get the item's effects, at most once a
     * second each. The first application per player plays the effect sound, later ones are silent.
     */
    private static final class Cloud {
        final ItemDefinition def;
        final UUID thrower;
        final org.bukkit.entity.AreaEffectCloud look;
        final long start, end;
        final java.util.Set<UUID> reached = new java.util.HashSet<>();
        final Map<UUID, Long> lastApplied = new HashMap<>();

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
        // vanilla only applies (and asks us) when the cloud carries an effect: one stand-in, never actually given
        org.bukkit.potion.PotionEffectType standIn = d.effects().stream()
                .filter(e -> e instanceof PotionItemEffect).map(e -> ((PotionItemEffect) e).effect())
                .findFirst().orElse(org.bukkit.potion.PotionEffectType.LUCK);
        org.bukkit.entity.AreaEffectCloud look = w.spawn(ground, org.bukkit.entity.AreaEffectCloud.class, c -> {
            c.addCustomEffect(new org.bukkit.potion.PotionEffect(standIn, 20, 0), true);
            c.setColor(Color.fromRGB(d.color().value()));
            c.setRadius((float) spec.radius());
            c.setWaitTime(CLOUD_WAIT_TICKS);
            c.setDuration(spec.ticks());
            c.setReapplicationDelay((int) CLOUD_APPLY_EVERY);
            c.setPersistent(false);
            c.setSource(Bukkit.getPlayer(thrower));
        });
        Cloud cloud = new Cloud(d, thrower, look, now, now + CLOUD_WAIT_TICKS + spec.ticks());
        clouds.add(cloud);
        w.playSound(look, CLOUD_LOOP, SoundCategory.PLAYERS, 1f, 1f);
    }

    private void tickClouds() {
        Iterator<Cloud> it = clouds.iterator();
        while (it.hasNext()) {
            Cloud c = it.next();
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
            if (age > 0 && age % CLOUD_LOOP_TICKS == 0 && c.end - now > 20) {
                c.look.getWorld().playSound(c.look, CLOUD_LOOP, SoundCategory.PLAYERS, 1f, 1f);
            }
            if (age % 2 == 0) c.look.setColor(vary(Color.fromRGB(c.def.color().value()))); // colour variation
        }
    }

    /** Like vanilla dust: a bit darker (up to 25%) and each channel shifted a little, per spawn. */
    private static Color vary(Color c) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double f = 0.75 + r.nextDouble() * 0.25;
        int red = (int) Math.min(255, c.getRed() * f * (0.9 + r.nextDouble() * 0.1));
        int green = (int) Math.min(255, c.getGreen() * f * (0.9 + r.nextDouble() * 0.1));
        int blue = (int) Math.min(255, c.getBlue() * f * (0.9 + r.nextDouble() * 0.1));
        return Color.fromRGB(red, green, blue);
    }

    /** The vanilla cloud found who stands in it: vanilla gives nothing, allowed players get the item's effects. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onCloudApply(org.bukkit.event.entity.AreaEffectCloudApplyEvent e) {
        Cloud c = null;
        for (Cloud x : clouds) if (x.look.equals(e.getEntity())) c = x;
        if (c == null) return;
        List<org.bukkit.entity.LivingEntity> standing = new ArrayList<>(e.getAffectedEntities());
        e.getAffectedEntities().clear();
        GameMatch m = matches.matchOf(c.thrower).orElse(null);
        MatchMember by = m == null ? null : m.member(c.thrower).orElse(null);
        final UUID throwerId = c.thrower;
        if (by == null) return;
        boolean positive = c.def.polarity() == ItemEffect.Polarity.POSITIVE;
        Player source = Bukkit.getPlayer(c.thrower);
        Color color = Color.fromRGB(c.def.color().value());
        for (org.bukkit.entity.LivingEntity le : standing) {
            if (!(le instanceof Player t)) continue;
            MatchMember mm = m.member(t.getUniqueId()).orElse(null);
            if (mm == null || !m.flow().participant(mm.uuid()).map(Participant::active).orElse(false)) continue;
            boolean self = mm.uuid().equals(c.thrower);
            if (!self && positive != (mm.team() == by.team())) continue;
            Long last = c.lastApplied.get(mm.uuid());
            if (last != null && now - last < CLOUD_APPLY_EVERY) continue;
            c.lastApplied.put(mm.uuid(), now);
            Player by2 = source != null ? source : t;
            boolean first = c.reached.add(mm.uuid());
            ItemDefinition def = c.def;
            Runnable apply = () -> CustomEffects.withItemColor(color, () -> {
                for (ItemEffect fx : def.effects()) applyHealing(fx, t, by2, throwerId);
            });
            if (first) apply.run();
            else CustomEffects.withSoundsMuted(apply);
        }
    }

    // ------------------------------------------------------------------ smoke

    private static ThrowableService instance;
    private static final String SMOKE_START = "tactical:throwable.smoke_start", SMOKE_LOOP = "tactical:throwable.smoke_loop",
            SMOKE_END = "tactical:throwable.smoke_end";
    private static final long SMOKE_LOOP_TICKS = 80, SMOKE_GROW_TICKS = 12;
    /** Smoke sounds, turned down (was 1). */
    private static final float SMOKE_VOLUME = 0.6f;
    /**
     * Dust per tick per square block of the smoke's shell (the whole sphere): big dust lives ~3 s on
     * average, so about 500 on a 3-block smoke at once, enough to overlap without gaps.
     */
    private static final double SMOKE_DUST_DENSITY = 0.16;
    private static final long SMOKE_DUST_EVERY = 2;
    private static final float SMOKE_DUST_SIZE = 4.0f;

    /**
     * A smoke: big dust particles in the item's colour filling a sphere of {@code cloud-radius} (sent with the "force"
     * flag, so they show even with particles turned down), kept to a few hundred at a time. Entering it gives the
     * effects ONCE per player (not again on re-entry). Players inside are invisible to everyone, armour and held
     * items included (they can still be hit); name tags are hidden across the smoke's edge. Spectators are not
     * affected: they see everyone, only the name tags of players inside a smoke are hidden from them.
     */
    private static final class Smoke {
        final ItemDefinition def;
        final UUID thrower;
        final Location centre;
        final double radius;
        final long start, end;
        final java.util.Set<UUID> applied = new java.util.HashSet<>();
        long spawned; // dust spawned so far: walks the shell evenly
        long spawnedInner; // same for the inner layer only players inside receive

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
    /** The smoke each (non-spectator) player is inside right now. */
    private final Map<UUID, Smoke> inside = new HashMap<>();
    /** Players this service made invisible (and whose equipment it hides from others). */

    /**
     * Whether two players are on the same side of every smoke: both outside all smoke, or inside the same one.
     * Name tags only show between such players.
     */
    public static boolean sameSmoke(UUID a, UUID b) {
        ThrowableService s = instance;
        return s == null || s.inside.get(a) == s.inside.get(b);
    }

    /** Whether the player is inside any smoke (spectators only lose these players' name tags). */
    public static boolean inSmoke(UUID player) {
        ThrowableService s = instance;
        return s != null && s.inside.containsKey(player);
    }

    private void startSmoke(Location at, ItemDefinition d, UUID thrower) {
        World w = at.getWorld();
        ItemDefinition.Cloud spec = d.throwable().cloud();
        // a full sphere centred on the floor under the burst: its lower half is in the floor (puffs there too, so the
        // edge where it meets the ground looks seamless)
        Location centre = at.clone();
        for (int i = 0; i < 4 && centre.getBlock().getRelative(org.bukkit.block.BlockFace.DOWN).isPassable(); i++) {
            centre.subtract(0, 1, 0);
        }
        centre.setY(Math.floor(centre.getY()) + 0.2);
        Smoke sm = new Smoke(d, thrower, centre, spec.radius(), now, now + spec.ticks());
        w.playSound(centre, SMOKE_START, SoundCategory.PLAYERS, SMOKE_VOLUME * 1.5f, 1f);
        w.playSound(centre, SMOKE_LOOP, SoundCategory.PLAYERS, SMOKE_VOLUME, 1f);
        smokes.add(sm);
    }

    private static final double GOLDEN = 0.6180339887498949, GOLDEN_ANGLE = Math.PI * (3 - Math.sqrt(5));

    /**
     * Big dust on the smoke's shell only (hollow: you can see inside it from inside). Points come from an even
     * spiral over the whole sphere, visited in a low-discrepancy order so every part of
     * the shell is refreshed equally; it grows out from the burst at first.
     */
    private void smokeDust(Smoke sm, long age) {
        double r = sm.radius * Math.min(1.0, (age + 1) / (double) SMOKE_GROW_TICKS);
        Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(sm.def.color().value()), SMOKE_DUST_SIZE);
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        World w = sm.centre.getWorld();
        int points = (int) Math.max(64, Math.round(4 * Math.PI * sm.radius * sm.radius * 4)); // ~4 per square block
        int n = (int) Math.ceil(4 * Math.PI * sm.radius * sm.radius * SMOKE_DUST_DENSITY * SMOKE_DUST_EVERY);
        if (age < SMOKE_GROW_TICKS) n *= 2; // denser while it builds up
        for (int i = 0; i < n; i++) {
            double f = (sm.spawned++ * GOLDEN) % 1.0;
            int k = (int) (f * points);
            double y = 1 - (k + 0.5) / points * 2; // 1 .. -1: the whole sphere
            double ring = Math.sqrt(Math.max(0, 1 - y * y));
            double phi = k * GOLDEN_ANGLE;
            double rr = r * (1 + rnd.nextDouble(-0.04, 0.04));
            double px = sm.centre.getX() + Math.cos(phi) * ring * rr, py = sm.centre.getY() + y * rr,
                    pz = sm.centre.getZ() + Math.sin(phi) * ring * rr;
            w.spawnParticle(Particle.DUST, px, py, pz, 1, 0, 0, 0, 0, dust, true); // force: shown with particles minimal
        }
        // from inside the shell looks thinner: a second, slightly smaller layer only for the players inside this smoke
        List<Player> insiders = new ArrayList<>();
        for (Map.Entry<UUID, Smoke> en : inside.entrySet()) {
            if (en.getValue() != sm) continue;
            Player p = Bukkit.getPlayer(en.getKey());
            if (p != null) insiders.add(p);
        }
        if (insiders.isEmpty()) return;
        for (int i = 0; i < n; i++) {
            double f = (sm.spawnedInner++ * GOLDEN + 0.5) % 1.0;
            int k = (int) (f * points);
            double y = 1 - (k + 0.5) / points * 2;
            double ring = Math.sqrt(Math.max(0, 1 - y * y));
            double phi = k * GOLDEN_ANGLE + GOLDEN_ANGLE / 2; // between the outer layer's points
            double rr = r * (SMOKE_INNER + rnd.nextDouble(-0.03, 0.03));
            double x = sm.centre.getX() + Math.cos(phi) * ring * rr, yy = sm.centre.getY() + y * rr,
                    z = sm.centre.getZ() + Math.sin(phi) * ring * rr;
            for (Player p : insiders) p.spawnParticle(Particle.DUST, x, yy, z, 1, 0, 0, 0, 0, dust, true);
        }
    }

    /** The inner layer's radius, as a part of the smoke's radius. */
    private static final double SMOKE_INNER = 0.85;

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
            if (age % SMOKE_DUST_EVERY == 0) smokeDust(sm, age);
            if (age > 0 && age % SMOKE_LOOP_TICKS == 0 && sm.end - now > 20) {
                sm.centre.getWorld().playSound(sm.centre, SMOKE_LOOP, SoundCategory.PLAYERS, SMOKE_VOLUME, 1f);
            }
            if (age < SMOKE_GROW_TICKS / 2) continue; // let it spread out first
            GameMatch m = matches.matchOf(sm.thrower).orElse(null);
            for (Player p : sm.centre.getWorld().getPlayers()) {
                boolean in = p.getGameMode() != org.bukkit.GameMode.SPECTATOR && sm.contains(p.getLocation().add(0, 0.9, 0));
                if (in) inside.put(p.getUniqueId(), sm);
                else if (inside.get(p.getUniqueId()) == sm) inside.remove(p.getUniqueId());
                if (in && m != null) enterSmoke(sm, m, p);
            }
        }
        syncVeils();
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
            for (ItemEffect e : sm.def.effects()) applyHealing(e, p, by2, sm.thrower);
        });
    }

    /**
     * How players (and glowing items, e.g. the dropped bomb) are drawn for each viewer ({@link SmokeVeil}), every tick:
     * <ul>
     *   <li>players on different sides of a smoke's edge (one inside, the other outside or in another smoke) are
     *       invisible to each other, armour and held items included, but can still hit each other. A glowing player
     *       is never made invisible (you would not see the glow through the smoke otherwise);</li>
     *   <li>a flashed viewer sees no glow outlines at all.</li>
     * </ul>
     * Dead players spectating a match see it as their team does while alive: teammates glow, opponents who are
     * invisible (shot) or on the other side of a smoke edge from the teammate they watch are hidden (for a spectator
     * the game draws "invisible" players see-through, so they are hidden from them entirely), and a flash on the
     * watched teammate takes the glow away for them too. Spectators themselves are never drawn.
     */
    /** Spectators -> the players hidden from them right now (invisible / smoked opponents), and this tick's wish. */
    private final Map<UUID, java.util.Set<UUID>> specHidden = new HashMap<>();
    private final Map<UUID, java.util.Set<UUID>> specHide = new HashMap<>();

    /** Hides / shows players for spectators as computed this tick; anyone no longer hidden is shown again. */
    private void applySpectatorHiding() {
        java.util.Set<UUID> viewers = new java.util.HashSet<>(specHidden.keySet());
        viewers.addAll(specHide.keySet());
        for (UUID vid : viewers) {
            Player v = Bukkit.getPlayer(vid);
            java.util.Set<UUID> want = specHide.getOrDefault(vid, java.util.Set.of());
            java.util.Set<UUID> had = specHidden.getOrDefault(vid, java.util.Set.of());
            if (v != null) {
                for (UUID id : had) {
                    Player t = Bukkit.getPlayer(id);
                    // shown again (unless a mimic hides them from this viewer: the mimic shows its own body instead)
                    if (t != null && !want.contains(id) && !Doubles.disguised(id)) v.showEntity(plugin, t);
                }
                for (UUID id : want) {
                    Player t = Bukkit.getPlayer(id);
                    if (t != null && v.canSee(t)) v.hideEntity(plugin, t);
                }
            }
            if (want.isEmpty() || v == null) specHidden.remove(vid);
            else specHidden.put(vid, new java.util.HashSet<>(want));
        }
        specHide.clear();
    }

    private void syncVeils() {
        if (!veil.available()) return;
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        java.util.Set<World> worlds = new java.util.HashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) worlds.add(p.getWorld());
        boolean resend = now % 10 == 0;
        for (World w : worlds) {
            List<Player> players = w.getPlayers();
            java.util.Set<UUID> flashed = new java.util.HashSet<>();
            for (Player v : players) if (CustomEffects.flashed(v)) flashed.add(v.getUniqueId());
            for (Player t : players) {
                if (t.getGameMode() == org.bukkit.GameMode.SPECTATOR) continue;
                Smoke ts = inside.get(t.getUniqueId());
                boolean glowing = t.isGlowing() || t.hasPotionEffect(org.bukkit.potion.PotionEffectType.GLOWING);
                // the invisibility shot: armour is hidden from opponents too (held items stay visible)
                boolean invisShot = t.hasPotionEffect(org.bukkit.potion.PotionEffectType.INVISIBILITY);
                GameMatch tm = matches.matchOf(t.getUniqueId()).orElse(null);
                MatchMember tMember = tm == null ? null : tm.member(t.getUniqueId()).orElse(null);
                Map<Player, Integer> modes = new HashMap<>();
                for (Player v : players) {
                    if (v == t) continue;
                    // a dead player of this match sees through the eyes of the teammate they watch (or their own)
                    boolean spectator = v.getGameMode() == org.bukkit.GameMode.SPECTATOR;
                    if (spectator && (tm == null || tm.member(v.getUniqueId()).isEmpty())) continue; // not in this match
                    Player pov = spectator && v.getSpectatorTarget() instanceof Player watched ? watched : v;
                    int mode = 0;
                    boolean teammate = tMember != null && tm.member(v.getUniqueId()).map(MatchMember::team).orElse(null) == tMember.team();
                    boolean smokeHide = inside.get(pov.getUniqueId()) != ts && !glowing && !teammate; // teammates show through smoke
                    if (spectator) {
                        boolean hide = !teammate && tMember != null && (smokeHide || invisShot);
                        if (hide) specHide.computeIfAbsent(v.getUniqueId(), k -> new java.util.HashSet<>()).add(t.getUniqueId());
                        if (flashed.contains(pov.getUniqueId()) || flashed.contains(v.getUniqueId())) mode |= SmokeVeil.NO_GLOW;
                        else if (TimedEffects.reveals(pov.getUniqueId(), t.getUniqueId()) || TimedEffects.reveals(v.getUniqueId(), t.getUniqueId())) mode |= SmokeVeil.GLOW;
                        else if (teammate) mode |= SmokeVeil.GLOW;
                        if (mode != 0) modes.put(v, mode);
                        continue;
                    }
                    if (smokeHide) mode |= SmokeVeil.HIDE;
                    if (invisShot && tMember != null && !teammate) {
                        mode |= SmokeVeil.HIDE;
                        if (!smokeHide) mode |= SmokeVeil.KEEP_HANDS; // invisibility shot: armour hidden, held items shown
                    }
                    if (flashed.contains(v.getUniqueId())) mode |= SmokeVeil.NO_GLOW;
                    else if (TimedEffects.reveals(v.getUniqueId(), t.getUniqueId())) mode |= SmokeVeil.GLOW; // revealing
                    else if (teammate) mode |= SmokeVeil.GLOW; // teammates always glow (in the team colour)
                    if (mode != 0) modes.put(v, mode);
                }
                if (!modes.isEmpty() || veil.targets().contains(t.getEntityId())) {
                    veil.set(t, modes, resend);
                    seen.add(t.getEntityId());
                }
            }
            if (flashed.isEmpty() && veil.targets().isEmpty()) continue;
            for (org.bukkit.entity.Item i : w.getEntitiesByClass(org.bukkit.entity.Item.class)) {
                if (!i.isGlowing() && !veil.targets().contains(i.getEntityId())) continue;
                Map<Player, Integer> modes = new HashMap<>();
                if (i.isGlowing()) {
                    for (Player v : players) if (flashed.contains(v.getUniqueId())) modes.put(v, SmokeVeil.NO_GLOW);
                }
                veil.set(i, modes, resend);
                seen.add(i.getEntityId());
            }
        }
        applySpectatorHiding();
        // placed stationary / detonatable potions glow for the owner's whole team (in their team colour)
        for (Placed pl : placed) {
            if (!pl.display.isValid()) continue;
            Map<Player, Integer> glow = new java.util.HashMap<>();
            for (UUID id : allies(pl)) {
                Player a = Bukkit.getPlayer(id);
                if (a != null && a.getWorld().equals(pl.display.getWorld())) glow.put(a, SmokeVeil.GLOW);
            }
            if (glow.isEmpty()) continue;
            veil.set(pl.display, glow, resend);
            seen.add(pl.display.getEntityId());
        }
        for (Integer id : new java.util.ArrayList<>(veil.targets())) if (!seen.contains(id)) veil.forget(id); // gone
    }

    /** Plays the end sound; players inside get their looks back right away. */
    private void endSmoke(Smoke sm, boolean animate) {
        inside.values().removeIf(x -> x == sm);
        stopSound(sm.centre.getWorld(), SMOKE_LOOP);
        if (animate) sm.centre.getWorld().playSound(sm.centre, SMOKE_END, SoundCategory.PLAYERS, SMOKE_VOLUME * 1.5f, 1f);
        syncVeils();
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

    /** The match while a potion may be lit: the live round and the 5 s countdown before it. */
    private GameMatch primeMatchOf(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m != null && !m.flow().isPaused() && m.state() == MatchState.ROUND_STARTING
                && m.flow().participant(p.getUniqueId()).map(dev.tactical.engine.match.Participant::active).orElse(false)) return m;
        return liveMatchOf(p);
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
        veil.forget(e.getPlayer());
        primed.remove(e.getPlayer().getUniqueId());
        primedPiece.remove(e.getPlayer().getUniqueId());
    }
}
