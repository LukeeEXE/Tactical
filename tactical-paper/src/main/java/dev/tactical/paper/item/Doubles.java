package dev.tactical.paper.item;

import dev.tactical.engine.match.Participant;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.hud.NametagService;
import dev.tactical.paper.hud.TeamStyle;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.DyedItemColor;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Look-alikes, both drawn with mannequins (player-shaped entities with any skin):
 * <ul>
 *   <li><b>Mimic</b> (timed effect): opponents no longer see the player but a mannequin in their place with the skin
 *       and name of one of their own alive teammates, glowing in their team colour, armour dyed in it. It follows
 *       every move; hits on it go to the real player. Teammates (and the player) see nothing different.</li>
 *   <li><b>Mirage</b> (instant effect): a clone of the player (skin, armour, held items, name tag) sprint-jumps the
 *       way they were looking; the first hit of anything makes it burst into a flash for opponents who see it.</li>
 * </ul>
 */
public final class Doubles implements Listener {

    private static Doubles instance;

    static Doubles get() {
        return instance;
    }

    private record Disguise(UUID player, Mannequin body, TextDisplay tag, TeamId shownAs, Component name) {
    }

    private static final class Clone {
        final UUID owner;
        final Mannequin body;
        final TextDisplay tag;
        final Vector dir;
        final long until;

        Clone(UUID owner, Mannequin body, TextDisplay tag, Vector dir, long until) {
            this.owner = owner;
            this.body = body;
            this.tag = tag;
            this.dir = dir;
            this.until = until;
        }
    }

    /** Mirage flash: blinds opponents within this radius or looking at it (as a flash potion's burst). */
    static final double MIRAGE_FLASH_RADIUS = 4;
    static final int MIRAGE_FLASH_TICKS = 50;

    private final Plugin plugin;
    private final MatchService matches;
    private final Map<UUID, Disguise> disguises = new HashMap<>();
    private final List<Clone> clones = new ArrayList<>();
    private static final java.util.Set<UUID> BODIES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Disguised players (read by the name tag service: their own tag is hidden from opponents). */
    private static final java.util.Set<UUID> DISGUISED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private long ticks;

    Doubles(Plugin plugin, MatchService matches) {
        this.plugin = plugin;
        this.matches = matches;
        instance = this;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    /** Whether {@code player} is disguised (mimic): opponents do not see their real name tag. */
    public static boolean disguised(UUID player) {
        return DISGUISED.contains(player);
    }

    private MatchMember member(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        return m == null ? null : m.member(p.getUniqueId()).orElse(null);
    }

    private static boolean active(GameMatch m, UUID id) {
        return m.flow().participant(id).map(Participant::active).orElse(false);
    }

    private Mannequin spawnBody(Location at, ResolvableProfile profile) {
        return at.getWorld().spawn(at, Mannequin.class, b -> {
            b.setProfile(profile);
            b.setPersistent(false);
            b.setImmovable(true);
            b.setDescription(null);
            b.customName(null);
            b.setCustomNameVisible(false);
            b.setCollidable(false);
        });
    }

    private TextDisplay nameTag(Mannequin body, Component name) {
        TextDisplay d = body.getWorld().spawn(body.getLocation().add(0, 1.8, 0), TextDisplay.class, t -> {
            t.text(name);
            t.setBillboard(Display.Billboard.CENTER);
            t.setShadowed(false);
            t.setDefaultBackground(false);
            t.setBackgroundColor(Color.fromARGB(0x40000000));
            t.setPersistent(false);
            t.setTransformation(new Transformation(new Vector3f(0, 0.3f, 0), new AxisAngle4f(), new Vector3f(1), new AxisAngle4f()));
        });
        body.addPassenger(d);
        return d;
    }

    /** Copies armour and held items; {@code dye} (or null) recolours dyeable armour. */
    private static void dress(Mannequin body, Player from, Color dye) {
        EntityEquipment src = from.getEquipment(), dst = body.getEquipment();
        for (EquipmentSlot s : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET,
                EquipmentSlot.HAND, EquipmentSlot.OFF_HAND}) {
            ItemStack it = src.getItem(s);
            ItemStack copy = it == null ? null : it.clone();
            if (copy != null && dye != null && s != EquipmentSlot.HAND && s != EquipmentSlot.OFF_HAND && !copy.getType().isAir()
                    && copy.getType().name().startsWith("LEATHER_")) {
                copy.setData(DataComponentTypes.DYED_COLOR, DyedItemColor.dyedItemColor(dye));
            }
            dst.setItem(s, copy);
        }
    }

    // ------------------------------------------------------------------ mimic

    void startMimic(Player p) {
        if (disguises.containsKey(p.getUniqueId())) return; // already disguised: the timer is simply longer
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        MatchMember me = member(p);
        if (m == null || me == null) return;
        TeamId other = me.team().other();
        List<Player> candidates = new ArrayList<>();
        for (MatchMember mm : m.members()) {
            Player o = Bukkit.getPlayer(mm.uuid());
            if (mm.team() == other && o != null && active(m, mm.uuid())) candidates.add(o);
        }
        if (candidates.isEmpty()) return;
        Player as = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        Mannequin body = spawnBody(p.getLocation(), ResolvableProfile.resolvableProfile(as.getPlayerProfile()));
        body.setVisibleByDefault(false);
        body.setGlowing(true); // opponents see their own teammates glowing: so does the fake one
        Color teamColor = Color.fromRGB(TeamStyle.color(other).value());
        dress(body, p, teamColor);
        NametagService.addExtraEntry(other, body.getUniqueId().toString()); // glow in their team colour, no vanilla tag
        Component shownName = Component.text(as.getName(), TeamStyle.color(other));
        TextDisplay tag = nameTag(body, shownName);
        tag.setVisibleByDefault(false);
        BODIES.add(body.getUniqueId());
        DISGUISED.add(p.getUniqueId());
        disguises.put(p.getUniqueId(), new Disguise(p.getUniqueId(), body, tag, other, shownName));
        syncViewers(p, m, disguises.get(p.getUniqueId()));
    }

    /** Disguised players whose disguise is breaking (hit): their body flinches for a moment, then they show. */
    private final java.util.Set<UUID> breaking = new java.util.HashSet<>();

    /** How long the body is still seen flinching before the real player shows. */
    private static final int BREAK_TICKS = 4;

    /**
     * A disguised player was hit: the mimic ends. Opponents first see the body take the hit (red flash, hurt sound),
     * then the real player in its place.
     */
    private void breakMimic(Player p) {
        Disguise d = disguises.get(p.getUniqueId());
        if (d == null || !breaking.add(p.getUniqueId())) return;
        if (d.body().isValid()) {
            d.body().playHurtAnimation(0);
            d.body().getWorld().playSound(d.body().getLocation(), org.bukkit.Sound.ENTITY_PLAYER_HURT, org.bukkit.SoundCategory.PLAYERS, 1f, 1f);
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            breaking.remove(p.getUniqueId());
            TimedEffects t = TimedEffects.get();
            if (t != null) t.end(p, TimedEffect.Kind.MIMIC);
            if (disguises.containsKey(p.getUniqueId())) stopMimic(p);
        }, BREAK_TICKS);
    }

    /** Any hit from someone else on a disguised player (on its body or on the player) breaks the mimic. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDisguisedHit(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p) || !DISGUISED.contains(p.getUniqueId())) return;
        if (!dev.tactical.paper.arena.KillMethods.landed(e)) return;
        Player by = dev.tactical.paper.arena.KillMethods.attacker(e);
        if (by != null && !by.equals(p)) breakMimic(p);
    }

    void stopMimic(Player p) {
        breaking.remove(p.getUniqueId());
        Disguise d = disguises.remove(p.getUniqueId());
        DISGUISED.remove(p.getUniqueId());
        if (d == null) return;
        BODIES.remove(d.body().getUniqueId());
        NametagService.removeExtraEntry(d.shownAs(), d.body().getUniqueId().toString());
        if (d.tag().isValid()) d.tag().remove();
        if (d.body().isValid()) d.body().remove();
        for (Player v : p.getWorld().getPlayers()) v.showEntity(plugin, p);
    }

    /** Opponents see the body (not the player); everyone else sees the player (not the body). */
    private void syncViewers(Player p, GameMatch m, Disguise d) {
        for (Player v : p.getWorld().getPlayers()) {
            if (v.equals(p)) continue;
            boolean opponent = m.member(v.getUniqueId()).map(MatchMember::team).orElse(null) == d.shownAs();
            if (opponent) {
                if (v.canSee(p)) v.hideEntity(plugin, p);
                if (!v.canSee(d.body())) v.showEntity(plugin, d.body());
                if (!v.canSee(d.tag())) v.showEntity(plugin, d.tag());
            } else {
                if (!v.canSee(p)) v.showEntity(plugin, p);
                if (v.canSee(d.body())) v.hideEntity(plugin, d.body());
                if (v.canSee(d.tag())) v.hideEntity(plugin, d.tag());
            }
        }
    }

    private void tickMimic() {
        for (Disguise d : List.copyOf(disguises.values())) {
            Player p = Bukkit.getPlayer(d.player());
            GameMatch m = p == null ? null : matches.matchOf(p.getUniqueId()).orElse(null);
            if (p == null || m == null || !d.body().isValid() || !p.getWorld().equals(d.body().getWorld())) {
                if (p != null) stopMimic(p);
                else {
                    disguises.remove(d.player());
                    DISGUISED.remove(d.player());
                    if (d.body().isValid()) d.body().remove();
                    if (d.tag().isValid()) d.tag().remove();
                }
                continue;
            }
            Location at = p.getLocation();
            d.body().teleport(at, io.papermc.paper.entity.TeleportFlag.EntityState.RETAIN_PASSENGERS);
            d.body().setRotation(at.getYaw(), at.getPitch());
            Pose want = p.isSneaking() ? Pose.SNEAKING : Pose.STANDING;
            if (d.body().getPose() != want) d.body().setPose(want, true);
            Component want2 = p.isSneaking() ? Component.empty() : d.name(); // crouching hides it, like real name tags
            if (!want2.equals(d.tag().text())) d.tag().text(want2);
            if (ticks % 10 == 0) {
                dress(d.body(), p, Color.fromRGB(TeamStyle.color(d.shownAs()).value()));
                syncViewers(p, m, d); // players who came back, spectators...
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwing(PlayerAnimationEvent e) {
        Disguise d = disguises.get(e.getPlayer().getUniqueId());
        if (d != null && d.body().isValid()) d.body().swingMainHand();
    }

    // ------------------------------------------------------------------ mirage

    void mirage(Player p, int ticks) {
        MatchMember me = member(p);
        if (me == null) return;
        Location at = p.getLocation();
        Mannequin body = spawnBody(at, ResolvableProfile.resolvableProfile(p.getPlayerProfile()));
        body.setImmovable(false);
        body.setRotation(at.getYaw(), 0);
        dress(body, p, null);
        var maxHealth = body.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
        if (maxHealth != null) maxHealth.setBaseValue(1);
        body.setHealth(0.01);
        NametagService.addExtraEntry(me.team(), body.getUniqueId().toString()); // like its owner: no vanilla name tag
        TextDisplay tag = nameTag(body, Component.text(p.getName(), TeamStyle.color(me.team())));
        Vector dir = at.getDirection().setY(0);
        if (dir.lengthSquared() < 1e-4) dir = new Vector(0, 0, 1);
        dir.normalize();
        BODIES.add(body.getUniqueId());
        clones.add(new Clone(p.getUniqueId(), body, tag, dir, ticks + ticks()));
        p.getWorld().playSound(at, Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, SoundCategory.PLAYERS, 0.8f, 1.2f);
    }

    private long ticks() {
        return ticks;
    }

    private void tickClones() {
        for (Clone c : List.copyOf(clones)) {
            GameMatch m = matches.matchOf(c.owner).orElse(null);
            boolean over = m == null || !m.state().isRoundActive() || ticks >= c.until || !c.body.isValid();
            if (over) {
                if (c.body.isValid()) c.body.getWorld().spawnParticle(Particle.CLOUD, c.body.getLocation().add(0, 1, 0), 12, 0.2, 0.5, 0.2, 0.02);
                removeClone(c);
                continue;
            }
            // sprint-jumping straight ahead: a jump every time it lands, sprint speed in the air
            Vector v = c.body.getVelocity();
            double speed = 0.30;
            if (c.body.isOnGround()) c.body.setVelocity(new Vector(c.dir.getX() * 0.45, 0.42, c.dir.getZ() * 0.45));
            else c.body.setVelocity(new Vector(c.dir.getX() * speed, v.getY(), c.dir.getZ() * speed));
        }
    }

    private void removeClone(Clone c) {
        clones.remove(c);
        BODIES.remove(c.body.getUniqueId());
        GameMatch m = matches.matchOf(c.owner).orElse(null);
        TeamId team = m == null ? null : m.member(c.owner).map(MatchMember::team).orElse(null);
        if (team != null) NametagService.removeExtraEntry(team, c.body.getUniqueId().toString());
        if (c.tag.isValid()) c.tag.remove();
        if (c.body.isValid()) c.body.remove();
    }

    /** The clone's flash: like a flash potion bursting there, for the owner's opponents. */
    private void flash(Clone c) {
        Location at = c.body.getLocation().add(0, 1.0, 0);
        at.getWorld().playSound(at, Sound.ENTITY_FIREWORK_ROCKET_BLAST, SoundCategory.PLAYERS, 1.5f, 1.4f);
        at.getWorld().spawnParticle(Particle.FLASH, at, 1, 0, 0, 0, 0, Color.WHITE);
        at.getWorld().spawnParticle(Particle.END_ROD, at, 25, 0.3, 0.5, 0.3, 0.08);
        GameMatch m = matches.matchOf(c.owner).orElse(null);
        MatchMember by = m == null ? null : m.member(c.owner).orElse(null);
        if (by == null) return;
        Player owner = Bukkit.getPlayer(c.owner);
        for (MatchMember mm : m.members()) {
            if (mm.team() == by.team() || !active(m, mm.uuid())) continue;
            Player t = Bukkit.getPlayer(mm.uuid());
            if (t == null || !t.getWorld().equals(at.getWorld())) continue;
            boolean sees = t.getEyeLocation().distance(at) <= MIRAGE_FLASH_RADIUS
                    || ThrowableService.looksAtSphere(t, at, MIRAGE_FLASH_RADIUS, 16);
            if (sees) new FlashItemEffect(MIRAGE_FLASH_TICKS, ItemEffect.Polarity.NEGATIVE).apply(t, owner != null ? owner : t);
        }
    }

    // ------------------------------------------------------------------ hits

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBodyDamaged(EntityDamageEvent e) {
        Entity hit = e.getEntity();
        if (!BODIES.contains(hit.getUniqueId())) return;
        e.setCancelled(true);
        for (Clone c : List.copyOf(clones)) { // a mirage: the first hit of anything sets it off
            if (!c.body.equals(hit)) continue;
            flash(c);
            removeClone(c);
            return;
        }
        if (!(e instanceof EntityDamageByEntityEvent ed)) return;
        for (Disguise d : disguises.values()) { // a mimic: the real player takes the hit
            if (!d.body().equals(hit)) continue;
            Player p = Bukkit.getPlayer(d.player());
            if (p != null && !ed.getDamager().equals(p)) p.damage(e.getDamage(), ed.getDamager());
            return;
        }
    }

    private void tick() {
        ticks++;
        tickMimic();
        tickClones();
    }

    void shutdown() {
        for (Clone c : List.copyOf(clones)) removeClone(c);
        for (UUID id : List.copyOf(disguises.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) stopMimic(p);
        }
    }
}
