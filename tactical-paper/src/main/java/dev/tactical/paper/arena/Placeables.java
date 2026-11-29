package dev.tactical.paper.arena;

import dev.tactical.engine.match.Participant;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import io.papermc.paper.block.BlockPredicate;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemAdventurePredicate;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.keys.BlockTypeKeys;
import io.papermc.paper.registry.set.RegistrySet;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Blocks players may put on the map: construction blocks (infested stone, renamed), cobwebs and TNT, anywhere during a
 * live round. Players are in adventure mode, so match items carry "can place on: any block" (the placeables) and
 * "can break: construction block, cobweb" (every match item); the server only lets players break blocks that players
 * placed this round (never the map), without drops or silverfish. Everything placed is journaled, so the next round
 * starts from the original map.
 * <p>
 * TNT is lit the moment it is placed (80 ticks, like vanilla): the vanilla TNT entity is invisible to everyone, and
 * each viewer sees a block model instead, the regular one for the placer's team and a red-marked one for opponents,
 * with a red countdown above it (no shadow, always facing the viewer, hidden behind walls). The explosion hurts players
 * like vanilla TNT (no friendly fire, the placer can hurt themselves) but never breaks the map, only placed blocks.
 */
public final class Placeables implements Listener {

    public static final String TNT_MODEL = "tactical:tnt", ENEMY_TNT_MODEL = "tactical:enemy_tnt";
    private static final int TNT_FUSE = 80;
    private static final Component CONSTRUCTION_NAME = Component.text("Construction Block")
            .decoration(TextDecoration.ITALIC, false);

    private final Plugin plugin;
    private final Function<org.bukkit.World, Optional<MatchArena>> arenaOfWorld;
    private final org.bukkit.NamespacedKey itemKey;
    private final List<Lit> lit = new ArrayList<>();
    private BukkitTask task;

    private record Lit(TNTPrimed tnt, TeamId team, ItemDisplay own, ItemDisplay enemy, TextDisplay timer, MatchArena arena) {
        void remove() {
            for (Entity e : new Entity[]{tnt, own, enemy, timer}) if (e.isValid()) e.remove();
        }
    }

    Placeables(Plugin plugin, Function<org.bukkit.World, Optional<MatchArena>> arenaOfWorld, org.bukkit.NamespacedKey itemKey) {
        this.plugin = plugin;
        this.arenaOfWorld = arenaOfWorld;
        this.itemKey = itemKey;
    }

    void enable() {
        try { // self-check: the adventure-mode item data must build on this server
            for (Material m : new Material[]{Material.TNT, Material.COBWEB, Material.INFESTED_STONE, Material.STONE_SWORD}) {
                decorate(new ItemStack(m));
            }
        } catch (RuntimeException e) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "[placeables] item data failed; blocks cannot be placed", e);
        }
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    void disable() {
        if (task != null) task.cancel();
        org.bukkit.event.HandlerList.unregisterAll(this);
        for (Lit l : lit) l.remove();
        lit.clear();
    }

    // ------------------------------------------------------------------ items

    private static boolean placeable(Material m) {
        return m == Material.TNT || m == Material.COBWEB || m == Material.INFESTED_STONE;
    }

    /**
     * Adventure-mode permissions for a match item (hidden from the tooltip): every item may break construction blocks
     * and cobwebs; TNT, cobwebs and construction blocks may be placed on any block. Construction blocks get their name
     * and TNT its model.
     */
    public static ItemStack decorate(ItemStack item) {
        if (item == null || item.getType().isAir()) return item;
        item.setData(DataComponentTypes.CAN_BREAK, ItemAdventurePredicate.itemAdventurePredicate(List.of(
                BlockPredicate.predicate().blocks(RegistrySet.keySet(RegistryKey.BLOCK, BlockTypeKeys.COBWEB,
                        BlockTypeKeys.INFESTED_STONE)).build())));
        boolean place = placeable(item.getType());
        if (place) {
            item.setData(DataComponentTypes.CAN_PLACE_ON, ItemAdventurePredicate.itemAdventurePredicate(List.of(
                    BlockPredicate.predicate().build()))); // no block list: any block
        }
        if (item.getType() == Material.INFESTED_STONE) item.setData(DataComponentTypes.ITEM_NAME, CONSTRUCTION_NAME);
        if (item.getType() == Material.TNT) item.setData(DataComponentTypes.ITEM_MODEL, Key.key(TNT_MODEL));
        TooltipDisplay.Builder tip = TooltipDisplay.tooltipDisplay().addHiddenComponents(DataComponentTypes.CAN_BREAK);
        if (place) tip.addHiddenComponents(DataComponentTypes.CAN_PLACE_ON);
        TooltipDisplay old = item.getData(DataComponentTypes.TOOLTIP_DISPLAY);
        if (old != null) {
            tip.hideTooltip(old.hideTooltip());
            tip.addHiddenComponents(old.hiddenComponents().toArray(new io.papermc.paper.datacomponent.DataComponentType[0]));
        }
        item.setData(DataComponentTypes.TOOLTIP_DISPLAY, tip.build());
        return item;
    }

    // ------------------------------------------------------------------ placing and breaking

    /** The arena and the player's team, when the player is alive in a live round there. */
    private Optional<MatchArena> liveArena(Player p, Block at) {
        MatchArena a = arenaOfWorld.apply(at.getWorld()).orElse(null);
        if (a == null) return Optional.empty();
        GameMatch m = a.gameMatch();
        if (m.flow().isPaused() || !m.state().isRoundActive()) return Optional.empty();
        if (m.member(p.getUniqueId()).isEmpty()) return Optional.empty();
        if (!m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false)) return Optional.empty();
        return Optional.of(a);
    }

    /**
     * A place in a match world (called by the arena's "no building" rule). Returns true if it is handled: construction
     * blocks and cobwebs are placed by vanilla (only journaled here), TNT is cancelled and lit instead.
     */
    boolean handlePlace(BlockPlaceEvent e) {
        ItemStack hand = e.getItemInHand();
        if (!placeable(hand.getType())) return false;
        if (hand.hasItemMeta() && hand.getItemMeta().getPersistentDataContainer().has(itemKey)) return false; // the bomb
        Player p = e.getPlayer();
        Block b = e.getBlockPlaced();
        MatchArena a = liveArena(p, b).orElse(null);
        if (a == null) return false;
        if (hand.getType() != Material.TNT) return a.notePlaced(b, e.getBlockReplacedState().getBlockData());
        e.setCancelled(true);
        light(a, p, b);
        if (p.getGameMode() != GameMode.CREATIVE) {
            EquipmentSlot slot = e.getHand();
            ItemStack held = p.getInventory().getItem(slot);
            held.setAmount(held.getAmount() - 1);
            p.getInventory().setItem(slot, held.getAmount() <= 0 ? null : held);
        }
        return true;
    }

    /** A break in a match world: only blocks players placed this round, removed cleanly. Returns true if handled. */
    boolean handleBreak(BlockBreakEvent e) {
        MatchArena a = liveArena(e.getPlayer(), e.getBlock()).orElse(null);
        if (a == null || !a.isPlaced(e.getBlock())) return false;
        e.setCancelled(true); // removed by us: no drops, no silverfish
        Block b = e.getBlock();
        org.bukkit.block.data.BlockData was = b.getBlockData();
        if (a.breakPlaced(b)) {
            b.getWorld().playSound(b.getLocation().add(0.5, 0.5, 0.5), was.getSoundGroup().getBreakSound(), 1f, 0.8f);
            b.getWorld().spawnParticle(org.bukkit.Particle.BLOCK, b.getLocation().add(0.5, 0.5, 0.5), 20, 0.25, 0.25, 0.25, was);
        }
        return true;
    }

    // ------------------------------------------------------------------ TNT

    private void light(MatchArena a, Player p, Block b) {
        GameMatch m = a.gameMatch();
        TeamId team = m.member(p.getUniqueId()).map(MatchMember::team).orElse(null);
        Location at = b.getLocation().add(0.5, 0, 0.5);
        TNTPrimed tnt = b.getWorld().spawn(at, TNTPrimed.class, t -> {
            t.setFuseTicks(TNT_FUSE);
            t.setSource(p);
            t.setVisibleByDefault(false); // every viewer sees a block display instead
            t.setPersistent(false);
        });
        tnt.setVelocity(new org.bukkit.util.Vector()); // vanilla pops it up a little; placed TNT stays put
        ItemDisplay own = model(at, TNT_MODEL), enemy = model(at, ENEMY_TNT_MODEL);
        TextDisplay timer = b.getWorld().spawn(at.clone().add(0, 1.35, 0), TextDisplay.class, t -> {
            t.setBillboard(Display.Billboard.CENTER);
            t.setShadowed(false);
            t.setSeeThrough(false);
            t.setDefaultBackground(false);
            t.setBackgroundColor(Color.fromARGB(0));
            t.setPersistent(false);
            t.setTeleportDuration(1);
            t.text(countdown(TNT_FUSE));
        });
        b.getWorld().playSound(at, org.bukkit.Sound.ENTITY_TNT_PRIMED, 1f, 1f);
        Lit l = new Lit(tnt, team, own, enemy, timer, a);
        lit.add(l);
        showModels(l);
    }

    private ItemDisplay model(Location at, String model) {
        ItemStack look = new ItemStack(Material.TNT);
        look.setData(DataComponentTypes.ITEM_MODEL, Key.key(model));
        return at.getWorld().spawn(at.clone().add(0, 0.5, 0), ItemDisplay.class, d -> {
            d.setItemStack(look);
            d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            d.setVisibleByDefault(false);
            d.setPersistent(false);
            d.setTeleportDuration(1);
            d.setInterpolationDuration(2);
        });
    }

    private static Component countdown(int ticks) {
        String text = String.format(java.util.Locale.ROOT, "%.1f", Math.max(0, ticks) / 20.0);
        return Component.text(text, NamedTextColor.RED).shadowColor(ShadowColor.none());
    }

    /** Teammates of the placer (and spectators of that team) see the regular TNT, everyone else the enemy one. */
    private void showModels(Lit l) {
        GameMatch m = l.arena().gameMatch();
        for (Player v : l.tnt().getWorld().getPlayers()) {
            TeamId vt = m.member(v.getUniqueId()).map(MatchMember::team).orElse(null);
            boolean friend = vt != null && vt == l.team();
            if (friend != v.canSee(l.own())) {
                if (friend) v.showEntity(plugin, l.own());
                else v.hideEntity(plugin, l.own());
            }
            if (friend == v.canSee(l.enemy())) {
                if (friend) v.hideEntity(plugin, l.enemy());
                else v.showEntity(plugin, l.enemy());
            }
        }
    }

    private void tick() {
        Iterator<Lit> it = lit.iterator();
        while (it.hasNext()) {
            Lit l = it.next();
            GameMatch m = l.arena().gameMatch();
            boolean over = !m.state().isRoundActive() || !l.arena().world().equals(l.tnt().getWorld());
            if (!l.tnt().isValid() || over) { // exploded, or the round is over (then it never goes off)
                it.remove();
                l.remove();
                continue;
            }
            int fuse = l.tnt().getFuseTicks();
            Location at = l.tnt().getLocation();
            // vanilla swell in the last 10 ticks
            float swell = fuse < 10 ? 1f + (10 - fuse) / 10f * 0.3f : 1f;
            for (ItemDisplay d : new ItemDisplay[]{l.own(), l.enemy()}) {
                if (d.getLocation().distanceSquared(at.clone().add(0, 0.5, 0)) > 1.0e-4) d.teleport(at.clone().add(0, 0.5, 0));
                if (fuse < 10) {
                    d.setInterpolationDelay(0);
                    d.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(swell),
                            new AxisAngle4f()));
                }
                // vanilla white flash every 5 ticks: full brightness
                d.setBrightness(fuse / 5 % 2 == 0 ? new Display.Brightness(15, 15) : null);
            }
            if (l.timer().getLocation().distanceSquared(at.clone().add(0, 1.35, 0)) > 1.0e-4) l.timer().teleport(at.clone().add(0, 1.35, 0));
            if (fuse % 2 == 0) l.timer().text(countdown(fuse));
            if (m.flow().isPaused()) l.tnt().setFuseTicks(fuse + 1); // a paused match holds the fuse
            showModels(l);
        }
    }

    /** Explosions in a match never break the map: only blocks players placed go (cleanly). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        MatchArena a = arenaOfWorld.apply(e.getLocation().getWorld()).orElse(null);
        if (a == null) return;
        for (Block b : e.blockList()) if (a.isPlaced(b)) a.breakPlaced(b);
        e.blockList().clear();
    }
}
