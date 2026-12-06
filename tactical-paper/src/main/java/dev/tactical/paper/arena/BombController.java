package dev.tactical.paper.arena;

import dev.tactical.engine.bomb.DefuseProgress;
import dev.tactical.engine.bomb.PlantProgress;
import dev.tactical.engine.map.BombSite;
import dev.tactical.engine.match.MatchFlow;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.mode.BombRules;
import dev.tactical.engine.mode.ModeRules;
import dev.tactical.engine.record.EventTypes;
import dev.tactical.engine.record.RecordingSink;
import dev.tactical.engine.state.MatchState;
import dev.tactical.engine.team.Side;
import dev.tactical.paper.match.GameMatch;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Consumable;
import io.papermc.paper.datacomponent.item.CustomModelData;
import io.papermc.paper.datacomponent.item.consumable.ItemUseAnimation;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Server-authoritative bomb: carrier, drop/pickup, plant (hold use inside a site), planted bomb with indicator ring,
 * and defuse (sneak + completely stationary within the radius, checkpoint owned by the bomb).
 *
 * <p>The bomb ITEM is only a visual/input device: who carries the bomb is stored here, never inferred from items.
 * Sounds are vanilla placeholders until the Phase 5 sound registry.
 */
public final class BombController {

    /** Squared per-tick movement (blocks²) still counted as "stationary" (absorbs float noise). */
    private static final double STATIONARY_EPSILON_SQ = 0.0004;
    private static final double SITE_VERTICAL_TOLERANCE = 2.5;
    /** Hotbar slot of the bomb (slot 9 = index 8 is the shop during the buy phase). */
    public static final int BOMB_SLOT = 7;

    enum DefuseStop { RELEASED_SNEAK, MOVED, LEFT_RADIUS, DIED, DISCONNECTED, DAMAGED, NOT_ON_GROUND }

    private final GameMatch match;
    private final MatchFlow flow;
    private final World world;
    private final Map<String, BombSite> sites;
    private final BombRules rules;
    private final ModeRules mode;
    private final NamespacedKey itemKey;

    private UUID carrier;
    private Location carrierLast;
    private Location dropped;
    /**
     * The bomb on the ground: a real dropped item, frozen (no gravity, never picked up or merged by the game; pickup is
     * handled here). Two copies: the glowing one is shown only to the attacking team, the plain one to everyone else.
     */
    private org.bukkit.entity.Item droppedDisplay;
    private org.bukkit.entity.Item droppedGlow;
    /** The bomb in the air after Q: a real item with vanilla physics; becomes the dropped bomb where it lands. */
    private org.bukkit.entity.Item thrown;
    /** Glowing twin of the thrown bomb (same path), shown only to the attackers like the dropped one. */
    private org.bukkit.entity.Item thrownGlow;
    private UUID thrownBy;
    private long thrownAt;
    private static final long THROW_MAX_TICKS = 60;
    /** Name label above the dropped bomb (billboard centre). */
    private org.bukkit.entity.TextDisplay droppedLabel;
    /** Last place the carrier stood on solid ground well inside the map: where an out-of-bounds bomb ends up. */
    private Location lastSafe;
    private final dev.tactical.engine.geo.Region bounds;
    private final int voidY;
    /** How far inside the map border a rescued bomb must lie. */
    private static final double BORDER_MARGIN = 1.5;
    /** Glowing copy of the planted bomb, visible only to the attacking team. */
    private ItemDisplay plantedGlow;
    private Location planted;
    private ItemDisplay plantedDisplay;
    private PlantProgress plant;
    private DefuseProgress defuse;
    private final Map<UUID, Location> lastPositions = new HashMap<>();
    private final Map<UUID, Long> lastDamaged = new HashMap<>();
    private long ticks;

    /** Where the bomb lies on the ground at the start of every round (the map's bomb spawn). */
    private final Location spawn;

    BombController(GameMatch match, World world, Map<String, BombSite> sites, NamespacedKey itemKey, Location spawn,
                   dev.tactical.engine.geo.Region bounds, int voidY) {
        this.spawn = spawn;
        this.bounds = bounds;
        this.voidY = voidY;
        this.match = match;
        this.flow = match.flow();
        this.world = world;
        this.sites = sites;
        this.mode = match.rules();
        this.rules = match.rules().bomb();
        this.itemKey = itemKey;
    }

    // ------------------------------------------------------------------ item

    public ItemStack createItem() {
        ItemStack item = new ItemStack(Material.TNT);
        item.setData(DataComponentTypes.CONSUMABLE, Consumable.consumable()
                .consumeSeconds(3600f) // never completes: progress is counted server-side
                .animation(ItemUseAnimation.BLOCK)
                .hasConsumeParticles(false)
                .sound(Key.key("minecraft", "intentionally_empty"))
                .build());
        item.setData(DataComponentTypes.CUSTOM_MODEL_DATA, CustomModelData.customModelData().addString("tactical:bomb").build());
        item.setData(DataComponentTypes.MAX_STACK_SIZE, 1);
        item.editMeta(m -> {
            m.displayName(Component.text("Bomb", NamedTextColor.RED).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false));
            m.lore(dev.tactical.paper.item.ItemLore.lines(dev.tactical.paper.item.ItemCategory.OBJECTIVE,
                    dev.tactical.paper.item.ItemLore.description(
                            "Plant it on a bomb site, then hold the site",
                            "until it explodes after <white>" + mode.bombTicks() / 20 + "s</white>.",
                            "Defenders win the round if they defuse it."),
                    List.of(dev.tactical.paper.item.ItemLore.Usage.HOLD_RIGHT_CLICK_PLANT),
                    List.of(Component.text()
                            .append(Component.text("[Q]", NamedTextColor.WHITE))
                            .append(Component.text(" > ", NamedTextColor.GRAY))
                            .append(Component.text("Press Q to Drop or Throw It", dev.tactical.paper.item.ItemLore.USAGE))
                            .build().decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false))));
            m.getPersistentDataContainer().set(itemKey, PersistentDataType.STRING, "bomb");
        });
        return item;
    }

    public boolean isBombItem(ItemStack item) {
        return item != null && item.hasItemMeta()
                && "bomb".equals(item.getItemMeta().getPersistentDataContainer().get(itemKey, PersistentDataType.STRING));
    }

    // ------------------------------------------------------------------ round lifecycle

    /** New round: remove everything and give the bomb to a random alive attacker (real players preferred). */
    void onRoundStart() {
        removeEntities();
        carrier = null;
        dropped = null;
        lastSafe = null;
        planted = null;
        plant = new PlantProgress(mode.plantTicks());
        defuse = null;
        lastPositions.clear();
        // The bomb starts on the ground at the map's bomb spawn; an attacker picks it up by walking over it.
        dropAt(spawn.clone(), null, "spawn");
    }

    void onRoundEnd() {
        if (plant != null) plant.interrupt();
        Player c = carrier == null ? null : Bukkit.getPlayer(carrier);
        if (c != null) c.clearActiveItem();
    }

    void removeEntities() {
        removeDropped();
        removePlanted();
    }

    private void removeDropped() {
        if (droppedDisplay != null) droppedDisplay.remove();
        if (droppedGlow != null) {
            redGlowTeam().removeEntry(droppedGlow.getUniqueId().toString());
            droppedGlow.remove();
        }
        if (droppedLabel != null) droppedLabel.remove();
        if (thrown != null) thrown.remove();
        if (thrownGlow != null) {
            redGlowTeam().removeEntry(thrownGlow.getUniqueId().toString());
            thrownGlow.remove();
        }
        thrown = null;
        thrownGlow = null;
        droppedDisplay = null;
        droppedGlow = null;
        droppedLabel = null;
    }

    private void removePlanted() {
        if (plantedDisplay != null) plantedDisplay.remove();
        if (plantedGlow != null) plantedGlow.remove();
        plantedDisplay = null;
        plantedGlow = null;
    }

    /** A bomb model; the glowing one is hidden from everyone by default and shown to attackers by {@link #syncGlow}. */
    private ItemDisplay bombDisplay(Location at, float scale, boolean glow) {
        return world.spawn(at, ItemDisplay.class, d -> {
            d.setItemStack(createItem());
            d.setPersistent(false);
            d.setVisibleByDefault(false);
            if (glow) {
                d.setGlowing(true);
                d.setGlowColorOverride(Color.RED);
            }
            d.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(scale), new AxisAngle4f()));
        });
    }

    /** Attackers (alive or spectating) see the glowing bomb; defenders and anyone else see the plain one. */
    private void syncGlow() {
        if (droppedDisplay == null && plantedDisplay == null && thrown == null) return;
        org.bukkit.plugin.Plugin plugin = org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(BombController.class);
        dev.tactical.engine.team.TeamId attackers = flow.teamOn(dev.tactical.engine.team.Side.ATTACKERS);
        for (Player p : world.getPlayers()) {
            boolean attacker = match.member(p.getUniqueId()).map(m -> m.team() == attackers).orElse(false);
            for (org.bukkit.entity.Entity[] pair : new org.bukkit.entity.Entity[][]{{droppedDisplay, droppedGlow},
                    {thrown, thrownGlow}, {plantedDisplay, plantedGlow}}) {
                if (pair[0] == null || pair[1] == null) continue;
                org.bukkit.entity.Entity shown = attacker ? pair[1] : pair[0];
                org.bukkit.entity.Entity hidden = attacker ? pair[0] : pair[1];
                if (!p.canSee(shown)) p.showEntity(plugin, shown);
                if (p.canSee(hidden)) p.hideEntity(plugin, hidden);
            }
        }
    }

    private void giveTo(UUID id, String reason) {
        carrier = id;
        dropped = null;
        removeDropped();
        Player p = Bukkit.getPlayer(id);
        if (p != null) {
            removeBombItems(p);
            // round start: its own slot when free; picked up: the first free hotbar slot, else the first free slot.
            // Nothing is ever pushed out; only a full inventory falls back to swapping with the bomb slot.
            var inv = p.getInventory();
            int slot = reason.equals("assigned") && empty(inv.getItem(BOMB_SLOT)) ? BOMB_SLOT : -1;
            for (int i = 0; i < 9 && slot < 0; i++) if (empty(inv.getItem(i))) slot = i;
            if (slot < 0) slot = inv.firstEmpty();
            if (slot < 0) {
                slot = BOMB_SLOT;
                ItemStack existing = inv.getItem(BOMB_SLOT);
                inv.setItem(BOMB_SLOT, null);
                if (existing != null) inv.addItem(existing).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
            }
            inv.setItem(slot, createItem());
            carrierLast = p.getLocation();
            if (dropped == null && safeGround(groundBelow(p.getLocation()))) lastSafe = p.getLocation();
            p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1f, 0.8f);
        }
        match.recorder().record(reason.equals("assigned") ? EventTypes.BOMB_ASSIGN : EventTypes.BOMB_PICKUP, List.of(id),
                match.member(id).map(m -> m.team()).orElse(null), loc(p == null ? null : p.getLocation()));
    }

    private static boolean empty(ItemStack it) {
        return it == null || it.getType().isAir();
    }

    /** Drops the bomb where the carrier stands (death, disconnect, Q). */
    void dropFromCarrier(String reason) {
        if (carrier == null) return;
        UUID id = carrier;
        Player p = Bukkit.getPlayer(id);
        Location at = p != null && p.getWorld().equals(world) ? p.getLocation() : carrierLast;
        if (p != null) {
            p.clearActiveItem();
            removeBombItems(p);
        }
        carrier = null;
        if (plant != null) plant.interrupt();
        if (at == null) return; // virtual carrier: the bomb simply leaves play with them
        if (reason.equals("dropped") && p != null) {
            // Thrown like a vanilla drop; it becomes the dropped bomb where it lands. The dropper cannot pick it
            // straight back up.
            noPickupUntil.put(id, ticks + DROP_PICKUP_DELAY_TICKS);
            throwFrom(p);
            return;
        }
        dropAt(at, id, reason);
    }

    /** Vanilla drop motion: 0.3 along the view, +0.1 up, from just below the eyes. */
    private void throwFrom(Player p) {
        removeDropped();
        Location eye = p.getEyeLocation().subtract(0, 0.3, 0);
        org.bukkit.util.Vector v = eye.getDirection().multiply(0.3).add(new org.bukkit.util.Vector(0, 0.1, 0));
        // Two items on exactly the same path: the plain one for everyone else, the glowing one for the attackers.
        thrown = thrownItem(eye, v, false);
        thrownGlow = thrownItem(eye, v, true);
        thrownBy = p.getUniqueId();
        thrownAt = ticks;
        droppedLabel = bombLabel(eye.clone().add(0, 0.85, 0));
        syncGlow();
        sparks(eye);
    }

    /** "Bomb" label (billboard centre, no shadow) shown above the bomb on the ground and in the air. */
    private org.bukkit.entity.TextDisplay bombLabel(Location at) {
        return world.spawn(at, org.bukkit.entity.TextDisplay.class, t -> {
            t.text(Component.text("Bomb", NamedTextColor.RED));
            t.setBillboard(org.bukkit.entity.Display.Billboard.CENTER);
            t.setPersistent(false);
            t.setShadowed(false);
            t.setDefaultBackground(false);
            t.setBackgroundColor(Color.fromARGB(0x40000000));
            t.setTeleportDuration(1); // smooth while it follows the thrown bomb
        });
    }

    private org.bukkit.entity.Item thrownItem(Location at, org.bukkit.util.Vector v, boolean glow) {
        return world.dropItem(at, createItem(), i -> {
            i.setPickupDelay(Integer.MAX_VALUE);
            i.setCanMobPickup(false);
            i.setInvulnerable(true);
            i.setPersistent(false);
            i.setVelocity(v);
            i.setVisibleByDefault(false);
            if (glow) {
                i.setGlowing(true);
                redGlowTeam().addEntry(i.getUniqueId().toString());
            }
        });
    }

    /** The pulsing critical-hit sparks around the bomb on the ground or in the air. */
    private void sparks(Location at) {
        world.spawnParticle(org.bukkit.Particle.CRIT, at.clone().add(0, 0.35, 0), 6, 0.15, 0.15, 0.15, 0.12);
    }

    /** Thrown bomb landed (or flew too long / fell out of the map): turn it into the dropped bomb right there. */
    private void tickThrown() {
        if (thrown == null) return;
        boolean gone = !thrown.isValid();
        Location at = gone ? null : thrown.getLocation();
        boolean lost = at != null && (at.getY() < voidY || (bounds != null && !bounds.contains(at.getX(), at.getY(), at.getZ())));
        if (!gone && droppedLabel != null && droppedLabel.isValid()) {
            droppedLabel.teleport(at.clone().add(0, 0.85, 0)); // the label flies with the bomb
        }
        if (!gone && !lost && !thrown.isOnGround() && ticks - thrownAt < THROW_MAX_TICKS) return;
        org.bukkit.entity.Item t = thrown;
        thrown = null;
        if (t.isValid()) t.remove();
        if (thrownGlow != null) {
            redGlowTeam().removeEntry(thrownGlow.getUniqueId().toString());
            if (thrownGlow.isValid()) thrownGlow.remove();
            thrownGlow = null;
        }
        UUID by = thrownBy;
        thrownBy = null;
        if (at == null) at = carrierLast != null ? carrierLast : spawn;
        dropAt(at, by, "dropped", true);
    }

    private static final long DROP_PICKUP_DELAY_TICKS = 40;
    private final Map<UUID, Long> noPickupUntil = new HashMap<>();

    private void dropAt(Location at, UUID by, String reason) {
        dropAt(at, by, reason, false);
    }

    /** {@code exact}: keep the x/z where it landed (a thrown bomb) instead of the block centre. */
    private void dropAt(Location at, UUID by, String reason, boolean exact) {
        Location ground = groundBelow(at);
        if (exact) {
            ground.setX(at.getX());
            ground.setZ(at.getZ());
        }
        if (!safeGround(ground)) {
            // Out of bounds, over the void or with nothing under it: it would be lost. Put it back where the carrier last
            // stood safely (at least BORDER_MARGIN inside the border), or at the bomb spawn.
            Location fallback = lastSafe != null ? groundBelow(lastSafe) : null;
            ground = fallback != null && safeGround(fallback) ? fallback : groundBelow(spawn);
            reason = reason + "_rescued";
        }
        dropped = ground;
        removeDropped();
        Location itemAt = ground.clone().add(0, 0.05, 0);
        droppedDisplay = droppedItem(itemAt, false);
        droppedGlow = droppedItem(itemAt, true);
        droppedLabel = bombLabel(ground.clone().add(0, 0.85, 0));
        syncGlow();
        Map<String, Object> data = loc(ground);
        data.put("reason", reason);
        match.recorder().record(EventTypes.BOMB_DROP, by == null ? List.of() : List.of(by),
                by == null ? null : match.member(by).map(m -> m.team()).orElse(null), data);
    }

    /** A frozen dropped bomb item: no gravity, no despawn, never picked up or merged by the game. */
    private org.bukkit.entity.Item droppedItem(Location at, boolean glow) {
        return world.dropItem(at, createItem(), i -> {
            i.setGravity(false);
            i.setVelocity(new org.bukkit.util.Vector());
            i.setPickupDelay(Integer.MAX_VALUE); // 32767 = never: also stops merging
            i.setUnlimitedLifetime(true);
            i.setCanMobPickup(false);
            i.setInvulnerable(true);
            i.setPersistent(false);
            i.setVisibleByDefault(false);
            if (glow) {
                i.setGlowing(true);
                redGlowTeam().addEntry(i.getUniqueId().toString()); // dropped items glow in their team's colour
            }
        });
    }

    /** Main-scoreboard team that only colours the dropped bomb's glow red. */
    private static org.bukkit.scoreboard.Team redGlowTeam() {
        org.bukkit.scoreboard.Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
        org.bukkit.scoreboard.Team t = board.getTeam("tactical_bomb_glow");
        if (t == null) t = board.registerNewTeam("tactical_bomb_glow");
        if (!t.hasColor() || t.color() != NamedTextColor.RED) t.color(NamedTextColor.RED);
        return t;
    }

    /** Ground (as returned by groundBelow) that is solid, above the void and at least BORDER_MARGIN inside the bounds. */
    private boolean safeGround(Location g) {
        if (g == null || g.getY() <= voidY + 1) return false;
        // the block it rests on (for a half slab or stair step that is the block it is in)
        if (world.getBlockAt(g.getBlockX(), (int) Math.floor(g.getY() - 0.01), g.getBlockZ()).isPassable()) return false;
        return insideBorder(g);
    }

    private boolean insideBorder(Location l) {
        if (bounds == null) return true;
        double m = BORDER_MARGIN;
        return l.getX() >= bounds.min().x() + m && l.getX() <= bounds.max().x() + 1 - m
                && l.getZ() >= bounds.min().z() + m && l.getZ() <= bounds.max().z() + 1 - m
                && l.getY() >= bounds.min().y() && l.getY() <= bounds.max().y() + 1;
    }

    // ------------------------------------------------------------------ per tick

    void markDamaged(UUID id) {
        lastDamaged.put(id, ticks);
    }

    void tick() {
        ticks++;
        MatchState s = flow.state();
        if (s == MatchState.BUY_PHASE || s == MatchState.ROUND_STARTING || s == MatchState.ROUND_LIVE) {
            tickCarrier(s);
            tickPickup();
        }
        if (s == MatchState.BOMB_PLANTED && planted != null) {
            tickDefuse();
            if (ticks % 10 == 0) drawRing();
            if (ticks % beepInterval() == 0) {
                world.playSound(planted, "tactical:bomb.beep", org.bukkit.SoundCategory.BLOCKS, 0.6f, 1f);
                match.bus().publish(new dev.tactical.paper.match.MatchEvents.BombBeep());
            }
        }
        tickThrown();
        if (ticks % 10 == 0) {
            // pulsing critical-hit sparks on the dropped bomb, and on the bomb in the air after Q
            if (thrown != null && thrown.isValid()) sparks(thrown.getLocation());
            else if (dropped != null && carrier == null) sparks(dropped);
        }
        for (Player p : world.getPlayers()) lastPositions.put(p.getUniqueId(), p.getLocation());
        if (ticks % 10 == 0) syncGlow(); // newcomers, reconnects, spectators
    }

    private void tickCarrier(MatchState s) {
        if (carrier == null) return;
        Player p = Bukkit.getPlayer(carrier);
        Participant part = flow.participant(carrier).orElse(null);
        if (part == null || !part.active()) {
            dropFromCarrier("carrier_eliminated");
            return;
        }
        if (p == null) return; // virtual carrier
        carrierLast = p.getLocation();
        if (onGround(p) && safeGround(groundBelow(p.getLocation()))) lastSafe = p.getLocation();
        if (!hasBombItem(p)) p.getInventory().addItem(createItem()); // restore if something removed it
        boolean holding = s == MatchState.ROUND_LIVE && p.isHandRaised() && isBombItem(p.getActiveItem());
        Optional<BombSite> site = siteAt(p.getLocation());
        // a plant has to START on the site: raising the bomb outside and walking in does not count
        if (holding && !wasHolding) raisedOutside = site.isEmpty();
        wasHolding = holding;
        if (holding && raisedOutside) holding = false;
        if (holding && site.isPresent() && onGround(p)) {
            PlantProgress.Step step = plant.tick(carrier, site.get().id());
            switch (step) {
                case STARTED -> {
                    Map<String, Object> d = loc(p.getLocation());
                    d.put("site", site.get().id());
                    match.recorder().record(EventTypes.PLANT_START, List.of(carrier), part.team(), d);
                    world.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASEDRUM, 1f, 1.2f);
                }
                case COMPLETED -> completePlant(p, site.get());
                default -> { }
            }
            if (step != PlantProgress.Step.COMPLETED) {
                // progress is shown on the boss bar (see progress())
            }
        } else if (plant.planter().isPresent()) {
            String why = !holding ? "released" : site.isEmpty() ? "left_site" : "not_on_ground";
            plant.interrupt();
            match.recorder().record(EventTypes.PLANT_CANCEL, List.of(carrier), part.team(), Map.of("reason", why));
            dev.tactical.paper.hud.ActionBars.status(p, Component.text("Plant cancelled", NamedTextColor.GRAY));
        }
    }

    private boolean wasHolding, raisedOutside;

    private double plantFraction() {
        return plant.fraction();
    }

    /** Breaks a player-placed construction block (set by the arena); false if the block is not one. */
    private java.util.function.Predicate<org.bukkit.block.Block> constructionBreaker = b -> false;

    void setConstructionBreaker(java.util.function.Predicate<org.bukkit.block.Block> breaker) {
        this.constructionBreaker = breaker;
    }

    /**
     * Where a planted bomb comes to rest: under the planter's feet. Construction blocks under them (all the way down)
     * break first, so the bomb drops to the real floor; it lies on the actual top of what is there (half slabs,
     * stairs, carpets...), not on the block grid.
     */
    private Location restingSpot(Player p) {
        Location l = p.getLocation();
        double x = l.getX(), z = l.getZ();
        int top = (int) Math.floor(l.getY() - 0.01);
        boolean broke = false;
        for (double dx : new double[]{-0.3, 0, 0.3}) {
            for (double dz : new double[]{-0.3, 0, 0.3}) {
                int bx = (int) Math.floor(x + dx), bz = (int) Math.floor(z + dz);
                for (int y = top; y > top - 64; y--) {
                    org.bukkit.block.Block b = world.getBlockAt(bx, y, bz);
                    if (b.getType() != Material.INFESTED_STONE || !constructionBreaker.test(b)) break;
                    broke = true;
                }
            }
        }
        Location at = l.clone();
        at.setPitch(0);
        if (!broke) return at; // standing on the ground: that is exactly where it lies
        double lx = x - Math.floor(x), lz = z - Math.floor(z);
        for (int y = top; y > top - 64; y--) {
            double surface = topAt(world.getBlockAt((int) Math.floor(x), y, (int) Math.floor(z)), lx, lz);
            if (surface >= 0) {
                at.setY(y + surface);
                return at;
            }
        }
        return groundBelow(l);
    }

    /** The top of a block's collision shape above the point (lx, lz) inside it, or -1 when nothing is there. */
    public static double topAt(org.bukkit.block.Block b, double lx, double lz) {
        if (b.isPassable()) return -1;
        double top = -1;
        for (org.bukkit.util.BoundingBox box : b.getCollisionShape().getBoundingBoxes()) {
            if (lx >= box.getMinX() - 1e-6 && lx <= box.getMaxX() + 1e-6 && lz >= box.getMinZ() - 1e-6 && lz <= box.getMaxZ() + 1e-6) {
                top = Math.max(top, box.getMaxY());
            }
        }
        return top;
    }

    private void completePlant(Player p, BombSite site) {
        UUID planter = p.getUniqueId();
        Location at = restingSpot(p);
        if (!flow.bombPlanted(planter, site.id())) return; // engine rejected (state changed this tick)
        p.clearActiveItem();
        removeBombItems(p);
        carrier = null;
        planted = at.clone().add(0, 0, 0);
        defuse = new DefuseProgress(mode.defuseTicks(), mode.defuseCheckpointTicks());
        removePlanted();
        // The 0.6-scale block is centred on the display: half its height (0.3) up so it stands on the floor.
        plantedDisplay = bombDisplay(at.clone().add(0, 0.31, 0), 0.6f, false);
        plantedGlow = bombDisplay(at.clone().add(0, 0.31, 0), 0.6f, true);
        syncGlow();
        Map<String, Object> d = loc(at);
        d.put("site", site.id());
        match.recorder().record(EventTypes.BOMB_PLANT_LOCATION, List.of(planter), match.member(planter).map(m -> m.team()).orElse(null), d);
        world.playSound(at, Sound.ENTITY_TNT_PRIMED, 2f, 0.8f);
    }

    private void tickPickup() {
        if (dropped == null || carrier != null) return;
        Player best = null;
        double bestD = rules.pickupRadius() * rules.pickupRadius();
        for (Participant part : flow.participants()) {
            if (!part.active() || flow.sideOf(part.team()) != Side.ATTACKERS) continue;
            Player p = Bukkit.getPlayer(part.id());
            if (p == null || !p.getWorld().equals(world)) continue;
            Long blocked = noPickupUntil.get(p.getUniqueId());
            if (blocked != null && ticks < blocked) continue;
            double dx = p.getX() - dropped.getX(), dz = p.getZ() - dropped.getZ();
            double d = dx * dx + dz * dz;
            if (d <= bestD && Math.abs(p.getY() - dropped.getY()) <= 1.5) {
                bestD = d;
                best = p;
            }
        }
        if (best != null) giveTo(best.getUniqueId(), "picked_up");
    }

    private void tickDefuse() {
        if (defuse == null || defuse.completed()) return;
        Optional<UUID> current = defuse.defuser();
        if (current.isPresent()) {
            Optional<DefuseStop> stop = defuseBlocker(current.get());
            if (stop.isEmpty()) {
                defuseGrace = 0;
                step(current.get(), defuse.tick(current.get()));
                return;
            }
            // a one-tick hiccup (a sneak or position update arriving late) does not cost the defuse: it pauses for up
            // to DEFUSE_GRACE_TICKS; dying or leaving the game stops it at once
            boolean fatal = stop.get() == DefuseStop.DIED || stop.get() == DefuseStop.DISCONNECTED;
            if (!fatal && ++defuseGrace <= DEFUSE_GRACE_TICKS) return;
            defuseGrace = 0;
            DefuseProgress.Step s = defuse.interrupt();
            if (s == DefuseProgress.Step.INTERRUPTED) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("reason", stop.get().name());
                d.put("progress_ticks", defuse.progressTicks());
                d.put("checkpoint_reached", defuse.checkpointReached());
                match.recorder().record(EventTypes.DEFUSE_CANCEL, List.of(current.get()), team(current.get()), d);
                Player p = Bukkit.getPlayer(current.get());
                if (p != null) dev.tactical.paper.hud.ActionBars.status(p, Component.text("Defuse interrupted ("
                        + stopText(stop.get()) + ")" + (defuse.checkpointReached() ? " - checkpoint kept" : ""), NamedTextColor.GRAY));
            }
        }
        // Pick the nearest defender currently in a valid stance.
        List<Player> candidates = new ArrayList<>();
        for (Participant part : flow.participants()) {
            if (!part.active() || flow.sideOf(part.team()) != Side.DEFENDERS) continue;
            Player p = Bukkit.getPlayer(part.id());
            if (p != null && defuseBlocker(part.id()).isEmpty()) candidates.add(p);
        }
        candidates.stream().min(Comparator.comparingDouble(p -> p.getLocation().distanceSquared(planted)))
                .ifPresent(p -> step(p.getUniqueId(), defuse.tick(p.getUniqueId())));
    }

    /** Ticks a defuser may be out of a valid stance before the defuse is interrupted. */
    private static final int DEFUSE_GRACE_TICKS = 4;
    private int defuseGrace;

    private static String stopText(DefuseStop s) {
        return switch (s) {
            case RELEASED_SNEAK -> "stopped crouching";
            case MOVED -> "moved";
            case LEFT_RADIUS -> "too far from the bomb";
            case NOT_ON_GROUND -> "not on the ground";
            case DAMAGED -> "hit";
            case DIED -> "died";
            case DISCONNECTED -> "left";
        };
    }

    private void step(UUID id, DefuseProgress.Step s) {
        Player p = Bukkit.getPlayer(id);
        switch (s) {
            case STARTED -> {
                Map<String, Object> d = loc(p == null ? null : p.getLocation());
                d.put("from_ticks", defuse.progressTicks() - 1);
                match.recorder().record(EventTypes.DEFUSE_START, List.of(id), team(id), d);
                world.playSound(planted, Sound.BLOCK_IRON_TRAPDOOR_OPEN, 1f, 1.4f);
            }
            case CHECKPOINT -> {
                match.recorder().record(EventTypes.DEFUSE_CHECKPOINT, List.of(id), team(id),
                        Map.of("progress_ticks", defuse.progressTicks()), "OK", RecordingSink.Priority.CRITICAL);
                world.playSound(planted, Sound.BLOCK_NOTE_BLOCK_PLING, 1.5f, 1.8f);
            }
            case COMPLETED -> {
                if (flow.bombDefused(id)) world.playSound(planted, Sound.BLOCK_BEACON_DEACTIVATE, 2f, 1.2f);
                return;
            }
            default -> { }
        }
        if (defuse.progressTicks() % 20 == 0) {
            match.recorder().record(EventTypes.DEFUSE_PROGRESS, List.of(id), team(id), Map.of("progress_ticks", defuse.progressTicks()),
                    "OK", RecordingSink.Priority.LOW);
        }
        // progress is shown on the boss bar (see progress())
    }

    /** Why this defender cannot defuse right now (empty = valid stance this tick). */
    private Optional<DefuseStop> defuseBlocker(UUID id) {
        Participant part = flow.participant(id).orElse(null);
        Player p = Bukkit.getPlayer(id);
        if (part == null || !part.connected() || p == null) return Optional.of(DefuseStop.DISCONNECTED);
        if (!part.alive()) return Optional.of(DefuseStop.DIED);
        if (!p.getWorld().equals(world)) return Optional.of(DefuseStop.LEFT_RADIUS);
        double dx = p.getX() - planted.getX(), dz = p.getZ() - planted.getZ();
        if (dx * dx + dz * dz > rules.defuseRadius() * rules.defuseRadius() || Math.abs(p.getY() - planted.getY()) > SITE_VERTICAL_TOLERANCE) {
            return Optional.of(DefuseStop.LEFT_RADIUS);
        }
        if (!p.isSneaking()) return Optional.of(DefuseStop.RELEASED_SNEAK);
        if (!onGround(p)) return Optional.of(DefuseStop.NOT_ON_GROUND);
        Location last = lastPositions.get(id);
        if (last == null || !last.getWorld().equals(p.getWorld()) || last.distanceSquared(p.getLocation()) > STATIONARY_EPSILON_SQ) {
            return Optional.of(DefuseStop.MOVED);
        }
        if (rules.interruptDefuseOnDamage()) {
            Long dmg = lastDamaged.get(id);
            if (dmg != null && ticks - dmg <= 1) return Optional.of(DefuseStop.DAMAGED);
        }
        return Optional.empty();
    }

    void onDetonated() {
        if (planted == null) return;
        world.spawnParticle(Particle.EXPLOSION_EMITTER, planted, 3);
        world.playSound(planted, Sound.ENTITY_GENERIC_EXPLODE, 4f, 0.7f);
        if (rules.detonationKillRadius() > 0) blast(planted.clone(), rules.detonationKillRadius());
        removePlanted();
    }

    /** How long the blast takes to reach its full radius. */
    private static final int BLAST_TICKS = 40;

    /**
     * The blast: a sphere growing from the bomb to {@code radius} over {@link #BLAST_TICKS}; everyone it reaches dies
     * (through walls). Its edge is drawn with explosion particles and rumbles as it spreads.
     */
    private void blast(Location at, double radius) {
        org.bukkit.plugin.Plugin plugin = org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(BombController.class);
        new org.bukkit.scheduler.BukkitRunnable() {
            int t = 0;

            @Override
            public void run() {
                t++;
                if (!at.getWorld().equals(world) || flow.state().isTerminal()) {
                    cancel();
                    return;
                }
                double r = radius * Math.min(1.0, t / (double) BLAST_TICKS);
                double r2 = r * r;
                for (Player p : world.getPlayers()) {
                    if (p.getLocation().add(0, 0.9, 0).distanceSquared(at) <= r2
                            && flow.participant(p.getUniqueId()).map(Participant::active).orElse(false)) {
                        flow.eliminate(p.getUniqueId(), null, dev.tactical.engine.match.EliminationCause.BOMB);
                    }
                }
                java.util.concurrent.ThreadLocalRandom rnd = java.util.concurrent.ThreadLocalRandom.current();
                int n = (int) Math.min(36, 6 + r * 2.5);
                for (int i = 0; i < n; i++) { // a ring of blasts on the edge of the sphere, upper half
                    double yaw = rnd.nextDouble(Math.PI * 2), pitch = rnd.nextDouble(Math.PI / 2);
                    Location c = at.clone().add(Math.cos(yaw) * Math.cos(pitch) * r, Math.sin(pitch) * r * 0.6,
                            Math.sin(yaw) * Math.cos(pitch) * r);
                    world.spawnParticle(i % 3 == 0 ? Particle.EXPLOSION : Particle.LARGE_SMOKE, c, 1, 0.2, 0.2, 0.2, 0.01, null, true);
                }
                if (t % 5 == 0) world.playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 2.5f, 0.5f + t / (float) BLAST_TICKS * 0.3f);
                if (t >= BLAST_TICKS) cancel();
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    // ------------------------------------------------------------------ helpers

    private void drawRing() {
        Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(255, 40, 40), 1.0f);
        int points = (int) Math.max(24, Math.round(rules.defuseRadius() * 12));
        for (int i = 0; i < points; i++) {
            double a = 2 * Math.PI * i / points;
            world.spawnParticle(Particle.DUST, planted.getX() + Math.cos(a) * rules.defuseRadius(), planted.getY() + 0.1,
                    planted.getZ() + Math.sin(a) * rules.defuseRadius(), 1, dust);
        }
    }

    private int beepInterval() {
        // every second, twice a second under half the time, 4x under 20 %, and 6-7x a second in the last 5 seconds
        if (flow.stateTicksRemaining() <= 5 * 20) return 3;
        double left = flow.stateTicksRemaining() / (double) Math.max(1, mode.bombTicks());
        return left > 0.5 ? 20 : left > 0.2 ? 10 : 5;
    }

    Optional<BombSite> siteAt(Location l) {
        for (BombSite s : sites.values()) {
            if (s.outline().contains(l.getX(), l.getY(), l.getZ())) return Optional.of(s);
        }
        return Optional.empty();
    }

    /**
     * The ground under {@code l} at the centre of its block column: the real top of the first solid block at or below
     * it (a half slab's middle, a stair's step, a carpet...), searching up to 8 blocks down.
     */
    private Location groundBelow(Location l) {
        Location g = l.clone();
        g.setX(l.getBlockX() + 0.5);
        g.setZ(l.getBlockZ() + 0.5);
        g.setPitch(0);
        int start = (int) Math.floor(l.getY());
        for (int y = start; y > start - 9; y--) {
            double top = topAt(world.getBlockAt(g.getBlockX(), y, g.getBlockZ()), 0.5, 0.5);
            if (top >= 0 && y + top <= l.getY() + 0.01) {
                g.setY(y + top);
                return g;
            }
        }
        g.setY(start - 8);
        return g;
    }

    /**
     * Server-side ground check (Player#isOnGround is client-reported and spoofable): any block under the
     * player's hitbox corners within 0.1 blocks below the feet must be solid.
     */
    static boolean onGround(Player p) {
        Location l = p.getLocation();
        double y = l.getY() - 0.1;
        for (double dx : new double[]{-0.29, 0.29}) {
            for (double dz : new double[]{-0.29, 0.29}) {
                if (l.getWorld().getBlockAt((int) Math.floor(l.getX() + dx), (int) Math.floor(y), (int) Math.floor(l.getZ() + dz))
                        .isSolid()) return true;
            }
        }
        return false;
    }

    private boolean hasBombItem(Player p) {
        for (ItemStack i : p.getInventory().getContents()) if (isBombItem(i)) return true;
        return false;
    }

    void removeBombItems(Player p) {
        ItemStack[] contents = p.getInventory().getContents();
        for (int i = 0; i < contents.length; i++) if (isBombItem(contents[i])) p.getInventory().setItem(i, null);
        if (isBombItem(p.getItemOnCursor())) p.setItemOnCursor(null);
    }

    private dev.tactical.engine.team.TeamId team(UUID id) {
        return match.member(id).map(m -> m.team()).orElse(null);
    }

    static Map<String, Object> loc(Location l) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (l != null) {
            d.put("x", Math.round(l.getX() * 100) / 100.0);
            d.put("y", Math.round(l.getY() * 100) / 100.0);
            d.put("z", Math.round(l.getZ() * 100) / 100.0);
        }
        return d;
    }

    // ------------------------------------------------------------------ queries

    /** A plant or defuse in progress: fraction done, the defuse checkpoint (fraction; -1 for planting), whose team. */
    public record Progress(boolean defusing, double fraction, double checkpoint, dev.tactical.engine.team.TeamId team) {
    }

    /** What the boss bar shows under the timer while someone plants or defuses. */
    public Optional<Progress> progress() {
        if (defuse != null && defuse.defuser().isPresent()) {
            UUID id = defuse.defuser().get();
            return Optional.of(new Progress(true, defuse.fraction(), defuse.checkpointTicks() / (double) defuse.totalTicks(), team(id)));
        }
        if (plant != null && plant.planter().isPresent()) {
            UUID id = plant.planter().get();
            return Optional.of(new Progress(false, plant.fraction(), -1, team(id)));
        }
        return Optional.empty();
    }

    public Optional<UUID> carrier() {
        return Optional.ofNullable(carrier);
    }

    public Optional<Location> planted() {
        return Optional.ofNullable(planted);
    }

    /** Whether this player is the one defusing right now. */
    public boolean isDefusing(UUID id) {
        return defuse != null && !defuse.completed() && defuse.defuser().filter(id::equals).isPresent();
    }

    public Optional<DefuseProgress> defuse() {
        return Optional.ofNullable(defuse);
    }

    /** Where the dropped bomb lies (empty while carried or planted). */
    public Optional<Location> droppedAt() {
        return Optional.ofNullable(dropped).map(Location::clone);
    }

    public boolean isDropped() {
        return dropped != null;
    }

    /** Player pressed Q with the bomb. */
    boolean onManualDrop(Player p) {
        if (carrier == null || !carrier.equals(p.getUniqueId())) return false;
        MatchState s = flow.state();
        if (s != MatchState.BUY_PHASE && s != MatchState.ROUND_STARTING && s != MatchState.ROUND_LIVE) return false;
        dropFromCarrier("dropped");
        return true;
    }
}
