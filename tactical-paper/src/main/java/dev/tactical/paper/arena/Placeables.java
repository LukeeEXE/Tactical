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
 * TNT is lit the moment it is placed (80 ticks, like vanilla): a vanilla TNT entity seen by the placer's team, and a
 * look-alike seen by opponents drawn with the enemy texture (the pack retextures {@code tnt[unstable=true]}), with a
 * red countdown above it (no shadow, always facing the viewer, hidden behind walls). The explosion hurts players
 * like vanilla TNT (no friendly fire, the placer can hurt themselves) but never breaks the map, only placed blocks.
 */
public final class Placeables implements Listener {

    public static final String TNT_MODEL = "tactical:tnt";
    private static final int TNT_FUSE = 80;
    private static final Component CONSTRUCTION_NAME = Component.text("Construction Block")
            .decoration(TextDecoration.ITALIC, false);

    private final Plugin plugin;
    private final Function<org.bukkit.World, Optional<MatchArena>> arenaOfWorld;
    private final org.bukkit.NamespacedKey itemKey;
    private final List<Lit> lit = new ArrayList<>();
    private BukkitTask task;

    /** A lit TNT: the real one (seen by the placer's team) and its look-alike for opponents (never explodes). */
    private record Lit(TNTPrimed tnt, TNTPrimed look, TeamId team, TextDisplay timer, MatchArena arena) {
        void remove() {
            for (Entity e : new Entity[]{tnt, look, timer}) if (e.isValid()) e.remove();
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
        // vanilla TNT entities: the pack draws tnt[unstable=false] with the regular texture, unstable=true with the
        // enemy one (TNT never stands unstable on a map)
        TNTPrimed tnt = prime(at, p, false);
        TNTPrimed look = prime(at, p, true);
        look.setVisibleByDefault(false);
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
        Lit l = new Lit(tnt, look, team, timer, a);
        lit.add(l);
        showSides(l);
    }

    private static TNTPrimed prime(Location at, Player source, boolean enemyLook) {
        TNTPrimed t = at.getWorld().spawn(at, TNTPrimed.class, e -> {
            e.setFuseTicks(TNT_FUSE);
            e.setSource(source);
            e.setPersistent(false);
            org.bukkit.block.data.type.TNT data = (org.bukkit.block.data.type.TNT) Material.TNT.createBlockData();
            data.setUnstable(enemyLook);
            e.setBlockData(data);
        });
        t.setVelocity(new org.bukkit.util.Vector()); // vanilla pops it up a little; placed TNT stays put
        return t;
    }

    private static Component countdown(int ticks) {
        String text = String.format(java.util.Locale.ROOT, "%.1f", Math.max(0, ticks) / 20.0);
        return Component.text(text, NamedTextColor.RED).shadowColor(ShadowColor.none());
    }

    /** The placer's team sees the real TNT, everyone else the enemy look-alike. */
    private void showSides(Lit l) {
        GameMatch m = l.arena().gameMatch();
        for (Player v : l.tnt().getWorld().getPlayers()) {
            TeamId vt = m.member(v.getUniqueId()).map(MatchMember::team).orElse(null);
            boolean friend = vt != null && vt == l.team();
            if (friend != v.canSee(l.tnt())) {
                if (friend) v.showEntity(plugin, l.tnt());
                else v.hideEntity(plugin, l.tnt());
            }
            if (friend == v.canSee(l.look())) {
                if (friend) v.hideEntity(plugin, l.look());
                else v.showEntity(plugin, l.look());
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
            if (m.flow().isPaused()) { // a paused match holds the fuse
                fuse++;
                l.tnt().setFuseTicks(fuse);
            }
            if (l.look().isValid()) {
                if (l.look().getFuseTicks() != fuse) l.look().setFuseTicks(fuse);
                if (l.look().getLocation().distanceSquared(l.tnt().getLocation()) > 0.01) l.look().teleport(l.tnt().getLocation());
            }
            Location above = l.tnt().getLocation().add(0, 1.35, 0);
            if (l.timer().getLocation().distanceSquared(above) > 1.0e-4) l.timer().teleport(above);
            if (fuse % 2 == 0) l.timer().text(countdown(fuse));
            showSides(l);
        }
    }

    /** The look-alike never explodes (it goes away with the real one). */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPrime(org.bukkit.event.entity.ExplosionPrimeEvent e) {
        for (Lit l : lit) {
            if (l.look().equals(e.getEntity())) {
                e.setCancelled(true);
                l.look().remove();
                return;
            }
        }
    }

    /** Explosions in a match never break the map: only blocks players placed go (cleanly). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        MatchArena a = arenaOfWorld.apply(e.getLocation().getWorld()).orElse(null);
        if (a == null) return;
        for (Block b : e.blockList()) if (a.isPlaced(b)) a.breakPlaced(b);
        e.blockList().clear();
        for (Lit l : lit) if (l.tnt().equals(e.getEntity()) && l.look().isValid()) l.look().remove();
    }
}
