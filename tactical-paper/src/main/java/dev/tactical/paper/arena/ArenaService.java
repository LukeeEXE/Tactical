package dev.tactical.paper.arena;

import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import com.destroystokyo.paper.event.player.PlayerStopSpectatingEntityEvent;
import dev.tactical.engine.id.MatchId;
import dev.tactical.engine.map.MapDefinition;
import dev.tactical.engine.map.MapStatus;
import dev.tactical.engine.match.EliminationCause;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.record.EventTypes;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.lobby.LobbyService;
import dev.tactical.paper.map.MapService;
import dev.tactical.paper.map.MapWorlds;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchLifecycleHook;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

/**
 * Creates a {@link MatchArena} (private map instance) for every match that has a map, routes Bukkit events to the
 * right arena, and destroys the instance when the match is cleaned up.
 */
public final class ArenaService implements Service, Listener, MatchLifecycleHook {

    private final Plugin plugin;
    /** Base-kit equipper (the item service installs the real one). */
    private java.util.function.BiConsumer<org.bukkit.entity.Player, String> equipper = (p, kit) -> { };

    public void setEquipper(java.util.function.BiConsumer<org.bukkit.entity.Player, String> equipper) {
        this.equipper = equipper;
    }
    private final ConfigService config;
    private final MapService maps;
    private final MatchService matches;
    private final LobbyService lobby;
    private final Logger log;
    private final NamespacedKey itemKey;
    private final Map<MatchId, MatchArena> arenas = new HashMap<>();
    private final Map<UUID, Long> lastSpectatorInput = new HashMap<>();
    private final Placeables placeables;

    public ArenaService(Plugin plugin, ConfigService config, MapService maps, MatchService matches, LobbyService lobby, Logger log) {
        this.plugin = plugin;
        this.config = config;
        this.maps = maps;
        this.matches = matches;
        this.lobby = lobby;
        this.log = log;
        this.itemKey = new NamespacedKey(plugin, "item_id");
        this.placeables = new Placeables(plugin, this::arenaOfWorld, itemKey);
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        placeables.enable();
        matches.addHook(this);
        dev.tactical.paper.item.CustomEffects.setBlockClearer(b -> arenaOfWorld(b.getWorld())
                .ifPresentOrElse(a -> a.clearBlock(b), () -> b.setType(org.bukkit.Material.AIR)));
        dev.tactical.paper.item.SmokeVeil.clicks = this::onSpectatorClick;
        dev.tactical.paper.hud.NametagService.setBombCarrier(m -> arena(m.id()).flatMap(a -> a.bomb().carrier()));
        dev.tactical.paper.item.ThrowableService.reviver = this::revive;
        dev.tactical.paper.item.WallItemEffect.placer = (p, b) -> {
            MatchArena a = arenaOf(p).orElse(null);
            GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
            if (a == null || m == null || !m.state().isRoundActive() || !b.getWorld().equals(a.world())) return false;
            return a.placeBlock(b, org.bukkit.Material.INFESTED_STONE.createBlockData());
        };
        Defusing.defusing = id -> {
            Player p = Bukkit.getPlayer(id);
            return p != null && arenaOf(p).map(a -> a.bomb().isDefusing(id)).orElse(false);
        };
        dev.tactical.paper.item.CustomEffects.setBlockPlacer((b, data) -> arenaOfWorld(b.getWorld())
                .map(a -> a.placeBlock(b, data)).orElse(false));
    }

    @Override
    public void disable() {
        placeables.disable();
        HandlerList.unregisterAll(this);
    }

    public Optional<MatchArena> arena(MatchId id) {
        return Optional.ofNullable(arenas.get(id));
    }

    // ================================================================== lifecycle hook

    @Override
    public Optional<String> validate(MatchService.MatchRequest r) {
        if (r.mapId() == null) return Optional.empty();
        MapDefinition m = maps.map(r.mapId()).orElse(null);
        if (m == null) return Optional.of("Unknown map '" + r.mapId() + "'");
        if (!m.supportsMode(r.modeId())) return Optional.of("Map '" + m.id() + "' does not support mode " + r.modeId());
        boolean ok = m.status() == MapStatus.PUBLISHED || (r.test() && m.status() == MapStatus.VALIDATED);
        if (!ok) return Optional.of("Map '" + m.id() + "' is " + m.status() + "; validate"
                + (r.test() ? "" : " and publish") + " it first (/game map validate)");
        if (!r.test() && !m.enabled()) return Optional.of("Map '" + m.id() + "' is disabled");
        if (!maps.worlds().hasSnapshot(m.id())) return Optional.of("Map '" + m.id() + "' has no snapshot; run /game map validate");
        return Optional.empty();
    }

    @Override
    public List<String> kits(MatchService.MatchRequest r, List<String> pool) {
        return r.mapId() == null ? pool : maps.map(r.mapId()).map(m -> m.kits().filter(pool)).orElse(pool);
    }

    @Override
    public Map<String, Object> header(MatchService.MatchRequest r) {
        if (r.mapId() == null) return Map.of();
        MapDefinition m = maps.map(r.mapId()).orElseThrow();
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("map", m.id());
        h.put("map_version", m.version());
        h.put("map_name", m.name());
        Map<String, Object> sites = new LinkedHashMap<>();
        m.sites().values().forEach(s -> sites.put(s.id(), Map.of("outline",
                s.outline().points().stream().map(pt -> List.of(pt.x(), pt.y(), pt.z())).toList())));
        h.put("map_sites", sites);
        return h;
    }

    @Override
    public CompletableFuture<Void> prepare(GameMatch match, MatchService.MatchRequest r) {
        if (r.mapId() == null) return CompletableFuture.completedFuture(null);
        MapDefinition m = maps.map(r.mapId()).orElseThrow();
        long start = System.currentTimeMillis();
        return maps.worlds().createInstance(m.id(), match.id()).thenAccept(world -> {
            if (match.flow().isFinished()) { // aborted while loading
                maps.worlds().destroyInstance(world);
                return;
            }
            var g = config.general();
            MatchArena arena = new MatchArena(match, m, world, lobby, itemKey, (p, kit) -> equipper.accept(p, kit), g.positionIntervalTicks(), log);
            arenas.put(match.id(), arena);
            arena.start();
            log.info("[match=" + match.id() + "] map instance " + world.getKey() + " ready in " + (System.currentTimeMillis() - start) + " ms");
        });
    }

    @Override
    public void teardown(GameMatch match) {
        MatchArena arena = arenas.remove(match.id());
        if (arena == null) return;
        try {
            arena.evacuate();
        } finally {
            World w = arena.world();
            // Unload on the next tick so evacuation teleports have fully completed.
            Bukkit.getScheduler().runTask(plugin, () -> maps.worlds().destroyInstance(w));
        }
    }

    // ================================================================== event routing

    /** The teammate a dead participant is watching right now, if any (for the spectator panel). */
    public Player spectatorTargetOf(Player p) {
        MatchArena a = arenaOf(p).orElse(null);
        if (a == null || !a.spectators().isSpectating(p.getUniqueId())) return null;
        return a.spectators().target(p.getUniqueId()).map(Bukkit::getPlayer).orElse(null);
    }

    private Optional<MatchArena> arenaOf(Player p) {
        return matches.matchOf(p.getUniqueId()).map(GameMatch::id).map(arenas::get);
    }

    private Optional<MatchArena> arenaOfWorld(World w) {
        if (!MapWorlds.isInstance(w)) return Optional.empty();
        for (MatchArena a : arenas.values()) if (a.world().equals(w)) return Optional.of(a);
        return Optional.empty();
    }

    private boolean isActive(Player p) {
        return matches.matchOf(p.getUniqueId()).flatMap(m -> m.flow().participant(p.getUniqueId())).map(Participant::active).orElse(false);
    }

    /** Lethal damage never kills: the player is eliminated and becomes a spectator instantly (no death screen, no drops). */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;
        GameMatch m = matches.matchOf(victim.getUniqueId()).orElse(null);
        MatchArena arena = m == null ? null : arenas.get(m.id());
        if (arena == null || !isActive(victim)) return;
        arena.bomb().markDamaged(victim.getUniqueId());
        Player attacker = KillMethods.attacker(e);
        String method = KillMethods.method(e);
        UUID attackerId = attacker != null && m.isMember(attacker.getUniqueId()) ? attacker.getUniqueId() : null;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("victim", victim.getUniqueId());
        if (attackerId != null) d.put("attacker", attackerId);
        d.put("cause", e.getCause().name());
        d.put("method", method);
        d.put("amount", Math.round(e.getFinalDamage() * 100) / 100.0);
        d.put("health_before", Math.round(victim.getHealth() * 100) / 100.0);
        boolean lethal = e.getFinalDamage() >= victim.getHealth();
        d.put("lethal", lethal);
        m.recorder().record(EventTypes.DAMAGE, attackerId == null ? List.of(victim.getUniqueId()) : List.of(attackerId, victim.getUniqueId()),
                m.member(victim.getUniqueId()).map(MatchMember::team).orElse(null), d);
        if (!lethal) return;
        KillMethods.markLethal(e);
        e.setCancelled(true);
        EliminationCause cause = attackerId == null ? EliminationCause.ENVIRONMENT
                : attackerId.equals(victim.getUniqueId()) ? EliminationCause.SUICIDE : EliminationCause.KILLED;
        if (cause == EliminationCause.KILLED) {
            Map<String, Object> k = new LinkedHashMap<>();
            k.put("killer", attackerId);
            k.put("victim", victim.getUniqueId());
            k.put("weapon", attacker.getInventory().getItemInMainHand().getType().getKey().asString());
            k.put("method", method);
            k.put("projectile", e instanceof EntityDamageByEntityEvent ed && ed.getDamager() instanceof Projectile);
            k.put("location", BombController.loc(victim.getLocation()));
            m.recorder().record(EventTypes.PLAYER_KILL, List.of(attackerId, victim.getUniqueId()),
                    m.member(attackerId).map(MatchMember::team).orElse(null), k);
            attacker.playSound(attacker.getLocation(), org.bukkit.Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
        }
        MatchArena victimArena = arenas.get(m.id());
        if (victimArena != null && victim.getWorld().equals(victimArena.world()) && e.getCause() != EntityDamageEvent.DamageCause.VOID) {
            try { // nothing here may stop the elimination below (the lethal hit is already cancelled)
                WeaponDrops.beforeDeathDrop.accept(victim);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(java.util.logging.Level.WARNING, "[arena] before-death hook failed", ex);
            }
            victimArena.weaponDrops().dropFrom(victim); // their melee and ranged weapon stay on the ground
        }
        m.setKillMethod(victim.getUniqueId(), method);
        m.setFeedMethod(victim.getUniqueId(), method);
        m.setKillWeapon(victim.getUniqueId(), attacker == null ? null : KillMethods.weapon(e, attacker));
        m.flow().eliminate(victim.getUniqueId(), attackerId, cause);
    }

    /** Fallback if something kills a participant anyway (e.g. /kill): eliminate and respawn as spectator. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getPlayer();
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m == null || !arenas.containsKey(m.id())) return;
        e.setKeepInventory(true);
        e.getDrops().clear();
        e.setKeepLevel(true);
        e.setDroppedExp(0);
        e.deathMessage(null);
        m.flow().eliminate(p.getUniqueId(), null, EliminationCause.ENVIRONMENT);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent e) {
        arenaOf(e.getPlayer()).ifPresent(a -> {
            Location anchor = a.spectatorAnchor(e.getPlayer().getUniqueId()).orElse(a.spawnFor(e.getPlayer().getUniqueId(), 0));
            e.setRespawnLocation(anchor);
            Bukkit.getScheduler().runTask(plugin, () -> a.spectators().onEliminated(e.getPlayer(), anchor));
        });
    }

    /** Right-click on a dropped weapon: alive participants of that arena swap it with their own weapon of that kind. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onWeaponDropUse(org.bukkit.event.player.PlayerInteractEntityEvent e) {
        if (Defusing.is(e.getPlayer().getUniqueId())) return;
        if (!WeaponDrops.isDrop(e.getRightClicked())) return;
        e.setCancelled(true);
        if (e.getHand() != org.bukkit.inventory.EquipmentSlot.HAND) return;
        Player p = e.getPlayer();
        MatchArena a = arenaOfWorld(e.getRightClicked().getWorld()).orElse(null);
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        boolean pickupTime = m != null && (m.state().isRoundActive() || m.state() == dev.tactical.engine.state.MatchState.ROUND_END); // also the 7 s after a round
        if (a == null || m == null || arenas.get(m.id()) != a || !isActive(p) || !pickupTime || m.flow().isPaused()) return;
        a.weaponDrops().pickUp(p, e.getRightClicked());
    }

    /** Blocks with a screen that are not containers (containers are found by their block state). */
    private static final java.util.Set<org.bukkit.Material> UI_BLOCKS = java.util.EnumSet.of(
            org.bukkit.Material.CRAFTING_TABLE, org.bukkit.Material.ANVIL, org.bukkit.Material.CHIPPED_ANVIL,
            org.bukkit.Material.DAMAGED_ANVIL, org.bukkit.Material.ENCHANTING_TABLE, org.bukkit.Material.GRINDSTONE,
            org.bukkit.Material.STONECUTTER, org.bukkit.Material.LOOM, org.bukkit.Material.CARTOGRAPHY_TABLE,
            org.bukkit.Material.SMITHING_TABLE, org.bukkit.Material.ENDER_CHEST, org.bukkit.Material.LECTERN,
            org.bukkit.Material.BEACON, org.bukkit.Material.CRAFTER, org.bukkit.Material.RESPAWN_ANCHOR);

    /**
     * In a match nobody opens trapdoors, fence gates or anything with a screen (barrels, chests, furnaces, crafting
     * tables...): the map stays as built. Items in the hand still work (placing, throwing).
     */
    @EventHandler(priority = EventPriority.LOW)
    public void onUseMapBlock(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        if (arenaOf(e.getPlayer()).isEmpty() || e.getPlayer().getGameMode() == org.bukkit.GameMode.CREATIVE) return;
        org.bukkit.block.Block b = e.getClickedBlock();
        String n = b.getType().name();
        boolean blocked = n.endsWith("_TRAPDOOR") || n.endsWith("_FENCE_GATE") || UI_BLOCKS.contains(b.getType())
                || n.endsWith("SHULKER_BOX") || b.getState(false) instanceof org.bukkit.inventory.InventoryHolder;
        if (blocked) e.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
    }

    /** Structure voids are walls for players (spectators fly through); utility and arrows pass. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMoveIntoVoid(org.bukkit.event.player.PlayerMoveEvent e) {
        if (!e.hasChangedPosition() || e.getPlayer().getGameMode() == org.bukkit.GameMode.SPECTATOR) return;
        MatchArena a = arenaOfWorld(e.getTo().getWorld()).orElse(null);
        if (a == null || !a.blocksPlayer(e.getTo()) || a.blocksPlayer(e.getFrom())) return;
        Location back = e.getFrom().clone();
        back.setYaw(e.getTo().getYaw());
        back.setPitch(e.getTo().getPitch());
        e.setTo(back);
    }

    /** Map pickups: only alive participants of the match pick them up; they never merge with other items. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(org.bukkit.event.entity.EntityPickupItemEvent e) {
        MatchArena a = arenaOfWorld(e.getItem().getWorld()).orElse(null);
        if (a == null || !a.isPickup(e.getItem())) return;
        if (!(e.getEntity() instanceof Player p)) {
            e.setCancelled(true);
            return;
        }
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        boolean alive = m != null && arenas.get(m.id()) == a
                && m.flow().participant(p.getUniqueId()).map(dev.tactical.engine.match.Participant::active).orElse(false);
        if (!alive) {
            e.setCancelled(true);
            return;
        }
        // Armour is put on straight away; what was worn in that slot goes into the inventory.
        org.bukkit.inventory.ItemStack stack = e.getItem().getItemStack();
        org.bukkit.inventory.EquipmentSlot slot = stack.getType().getEquipmentSlot();
        if (slot.isArmor() && stack.getType() != org.bukkit.Material.CARVED_PUMPKIN) {
            e.setCancelled(true);
            org.bukkit.inventory.PlayerInventory inv = p.getInventory();
            org.bukkit.inventory.ItemStack old = inv.getItem(slot);
            inv.setItem(slot, stack.clone());
            boolean teamLeather = old != null && old.getType().name().startsWith("LEATHER_"); // the team's own: just replaced
            if (old != null && !old.getType().isAir() && !teamLeather) {
                inv.addItem(old).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
            }
            e.getItem().remove();
            p.playSound(p.getLocation(), org.bukkit.Sound.ITEM_ARMOR_EQUIP_GENERIC, 1f, 1f);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMerge(org.bukkit.event.entity.ItemMergeEvent e) {
        MatchArena a = arenaOfWorld(e.getEntity().getWorld()).orElse(null);
        if (a != null && (a.isPickup(e.getEntity()) || a.isPickup(e.getTarget()))) e.setCancelled(true);
        if (WeaponDrops.isDrop(e.getEntity()) || WeaponDrops.isDrop(e.getTarget())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        MatchArena a = arenaOf(e.getPlayer()).orElse(null);
        if (a == null) return;
        e.setCancelled(true); // items never leave a participant (Phase 3 defines tradeable items)
        if (a.bomb().isBombItem(e.getItemDrop().getItemStack())) {
            // A cancelled drop puts the item back into the inventory AFTER this handler, so drop on the next tick.
            Player p = e.getPlayer();
            Bukkit.getScheduler().runTask(plugin, () -> a.bomb().onManualDrop(p));
        }
    }

    // ------------------------------------------------------------------ projectiles

    /** A live round or the seconds right after it (post-round fights). */
    private static boolean fighting(GameMatch m) {
        return m.state().isRoundActive() || m.state() == dev.tactical.engine.state.MatchState.ROUND_END;
    }

    /** No shooting or throwing outside a live round (or its end). Bows and crossbows can still be drawn/charged. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onShootBow(org.bukkit.event.entity.EntityShootBowEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m != null && (!fighting(m) || m.flow().isPaused())) {
            e.setConsumeItem(false); // no arrow is fired, so none may be used up
            e.setCancelled(true);
            // The bow already took the arrow out of the inventory before this event (and a cancelled shot does not put
            // it back): return it next tick unless it came back by itself. Infinity bows never use one.
            org.bukkit.inventory.ItemStack ammo = e.getConsumable() == null ? null : e.getConsumable().clone();
            boolean infinite = e.getBow() != null && e.getBow().containsEnchantment(org.bukkit.enchantments.Enchantment.INFINITY)
                    && ammo != null && ammo.getType() == org.bukkit.Material.ARROW;
            int before = ammo == null ? 0 : count(p, ammo);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (ammo != null && !infinite && p.getGameMode() != org.bukkit.GameMode.CREATIVE && count(p, ammo) <= before) {
                    ammo.setAmount(1);
                    p.getInventory().addItem(ammo).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
                }
                p.updateInventory(); // undo the client's predicted arrow use
            });
        }
    }

    private static int count(Player p, org.bukkit.inventory.ItemStack like) {
        int n = 0;
        for (org.bukkit.inventory.ItemStack it : p.getInventory().getContents()) if (it != null && it.isSimilar(like)) n += it.getAmount();
        return n;
    }

    /** Thrown items (snowballs, pearls...) outside a live round: not thrown and not used up. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onThrow(com.destroystokyo.paper.event.player.PlayerLaunchProjectileEvent e) {
        GameMatch m = matches.matchOf(e.getPlayer().getUniqueId()).orElse(null);
        if (m != null && (!fighting(m) || m.flow().isPaused())) {
            e.setShouldConsume(false);
            e.setCancelled(true);
            Bukkit.getScheduler().runTask(plugin, e.getPlayer()::updateInventory);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLaunch(org.bukkit.event.entity.ProjectileLaunchEvent e) {
        if (!(e.getEntity().getShooter() instanceof Player p)) return;
        // stationary potions are thrown into place in the buy phase too (where they land is checked then)
        if (e.getEntity().getPersistentDataContainer().has(dev.tactical.paper.item.ThrowableService.STATIONARY_TOSS)) return;
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m != null && (!fighting(m) || m.flow().isPaused())) {
            e.setCancelled(true);
            Bukkit.getScheduler().runTask(plugin, p::updateInventory); // undo the client's predicted arrow use
        }
    }

    /** Projectiles pass straight through teammates (and dead players) instead of stopping on them. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onProjectileHit(org.bukkit.event.entity.ProjectileHitEvent e) {
        if (!(e.getHitEntity() instanceof Player hit) || !(e.getEntity().getShooter() instanceof Player shooter)) return;
        if (hit == shooter || !config.general().projectilesPassTeammates()) return;
        GameMatch m = matches.matchOf(shooter.getUniqueId()).orElse(null);
        if (m == null || !m.isMember(hit.getUniqueId())) return;
        MatchMember a = m.member(shooter.getUniqueId()).orElse(null);
        MatchMember b = m.member(hit.getUniqueId()).orElse(null);
        boolean hitAlive = m.flow().participant(hit.getUniqueId()).map(Participant::active).orElse(false);
        if (a != null && b != null && (a.team() == b.team() || !hitAlive)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        MatchArena a = arenaOf(p).orElse(null);
        if (a == null) return;
        boolean foreignTop = e.getView().getTopInventory().getType() != InventoryType.CRAFTING;
        boolean touchesBomb = a.bomb().isBombItem(e.getCurrentItem()) || a.bomb().isBombItem(e.getCursor())
                || (e.getHotbarButton() >= 0 && a.bomb().isBombItem(p.getInventory().getItem(e.getHotbarButton())));
        if (touchesBomb && (foreignTop || e.getSlotType() == InventoryType.SlotType.CRAFTING)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent e) {
        arenaOf(e.getPlayer()).ifPresent(a -> {
            if (a.bomb().isBombItem(e.getItem())) e.setCancelled(true);
        });
    }

    /**
     * Construction blocks are infested stone; vanilla spawns a silverfish when one breaks (or explodes).
     * Silverfish never belong in this game, so those spawns are cancelled everywhere on the server.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSilverfish(org.bukkit.event.entity.CreatureSpawnEvent e) {
        if (e.getSpawnReason() == org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.SILVERFISH_BLOCK) e.setCancelled(true);
    }

    /** Items and armor never lose durability in matches. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemDamage(org.bukkit.event.player.PlayerItemDamageEvent e) {
        if (matches.matchOf(e.getPlayer().getUniqueId()).isPresent()) e.setCancelled(true);
    }

    /** Map geometry is protected in match instances; only player blocks ({@link Placeables}) come and go. */
    private static final org.bukkit.NamespacedKey WALL_MINING = new org.bukkit.NamespacedKey("tactical", "pocket_wall_mining");

    /** Mining a pocket wall block is slower ({@link dev.tactical.paper.item.WallItemEffect#MINING_TIME}); any other block: normal. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onStartMining(org.bukkit.event.block.BlockDamageEvent e) {
        wallMining(e.getPlayer(), !e.isCancelled() && dev.tactical.paper.item.WallItemEffect.isWallBlock(e.getBlock()));
    }

    @EventHandler
    public void onStopMining(org.bukkit.event.block.BlockDamageAbortEvent e) {
        wallMining(e.getPlayer(), false);
    }

    private static void wallMining(Player p, boolean slower) {
        var attr = p.getAttribute(org.bukkit.attribute.Attribute.BLOCK_BREAK_SPEED);
        if (attr == null) return;
        boolean has = attr.getModifier(WALL_MINING) != null;
        if (slower == has) return;
        if (has) attr.removeModifier(WALL_MINING);
        else attr.addTransientModifier(new org.bukkit.attribute.AttributeModifier(WALL_MINING,
                1.0 / dev.tactical.paper.item.WallItemEffect.MINING_TIME - 1.0,
                org.bukkit.attribute.AttributeModifier.Operation.MULTIPLY_SCALAR_1));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBroken(BlockBreakEvent e) {
        wallMining(e.getPlayer(), false);
        if (!e.isCancelled()) dev.tactical.paper.item.WallItemEffect.forget(e.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (MapWorlds.isInstance(e.getBlock().getWorld()) && !placeables.handleBreak(e)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (MapWorlds.isInstance(e.getBlock().getWorld()) && !placeables.handlePlace(e)) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ spectating

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onStartSpectating(PlayerStartSpectatingEntityEvent e) {
        MatchArena a = arenaOf(e.getPlayer()).orElse(null);
        if (a == null || !a.spectators().isSpectating(e.getPlayer().getUniqueId())) return;
        UUID target = e.getNewSpectatorTarget().getUniqueId();
        if (!a.spectators().mayWatch(e.getPlayer().getUniqueId(), target)) e.setCancelled(true); // never enemies
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onStopSpectating(PlayerStopSpectatingEntityEvent e) {
        MatchArena a = arenaOf(e.getPlayer()).orElse(null);
        if (a == null || !a.spectators().isSpectating(e.getPlayer().getUniqueId())) return;
        Entity current = e.getSpectatorTarget();
        if (current instanceof Player t && a.spectators().mayWatch(e.getPlayer().getUniqueId(), t.getUniqueId())) {
            e.setCancelled(true); // sneak pressed: keep watching, move to the next teammate instead
            logInput(e.getPlayer(), "STOP_SPECTATING(sneak)");
            Bukkit.getScheduler().runTask(plugin, () -> a.spectators().cycle(e.getPlayer(), 1));
        }
    }

    /** The bomb can only be raised (to plant) while standing on a bomb site. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onRaiseBomb(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        MatchArena a = arenaOf(e.getPlayer()).orElse(null);
        if (a == null || !a.bomb().isBombItem(e.getItem())) return;
        if (a.bomb().siteAt(e.getPlayer().getLocation()).isPresent()) return;
        e.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        dev.tactical.paper.hud.ActionBars.status(e.getPlayer(), net.kyori.adventure.text.Component.text(
                "You can only plant on a bomb site", net.kyori.adventure.text.format.NamedTextColor.RED), 30);
    }

    /**
     * Spectators switch teammates with clicks: right-click the next one, left-click the previous one. Read from the
     * packets (see SmokeVeil.clicks): attached to a teammate's camera the client sends no usual interact / swing.
     */
    private void onSpectatorClick(UUID id, int direction) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = Bukkit.getPlayer(id);
            MatchArena a = p == null ? null : arenaOf(p).orElse(null);
            if (a == null || !a.spectators().isSpectating(id)) return;
            logInput(p, direction < 0 ? "CLICK(left)" : "CLICK(right)");
            if (debounce(p)) return;
            a.spectators().cycle(p, direction);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSpectatorScroll(PlayerItemHeldEvent e) {
        MatchArena a = arenaOf(e.getPlayer()).orElse(null);
        if (a == null || !a.spectators().isSpectating(e.getPlayer().getUniqueId())) return;
        logInput(e.getPlayer(), "HOTBAR(" + e.getPreviousSlot() + "->" + e.getNewSlot() + ")");
    }

    /** Spectator-menu teleports would let dead players fly to enemies: blocked for participants. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        if (e.getCause() != PlayerTeleportEvent.TeleportCause.SPECTATE) return;
        if (matches.matchOf(e.getPlayer().getUniqueId()).isPresent()) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ main hand first

    /** Using utility in the main hand never also uses the offhand item (a loaded crossbow would fire). */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onOffhandUse(PlayerInteractEvent e) {
        if (e.getHand() != org.bukkit.inventory.EquipmentSlot.OFF_HAND) return;
        if (!dev.tactical.paper.item.ItemService.mainHandHasPriority(e.getPlayer().getInventory().getItemInMainHand())) return;
        org.bukkit.Material off = e.getPlayer().getInventory().getItemInOffHand().getType();
        if (off != org.bukkit.Material.CROSSBOW && off != org.bukkit.Material.BOW) return;
        e.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onOffhandShoot(org.bukkit.event.entity.EntityShootBowEvent e) {
        if (e.getHand() != org.bukkit.inventory.EquipmentSlot.OFF_HAND || !(e.getEntity() instanceof Player p)) return;
        if (dev.tactical.paper.item.ItemService.mainHandHasPriority(p.getInventory().getItemInMainHand())) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ revive

    /** A revive burst: the nearest dead teammate of the thrower whose death spot it reaches comes back. */
    private List<Player> revive(Location at, double radius, UUID thrower) {
        GameMatch m = matches.matchOf(thrower).orElse(null);
        MatchArena a = m == null ? null : arenas.get(m.id());
        MatchMember by = m == null ? null : m.member(thrower).orElse(null);
        if (a == null || by == null || !at.getWorld().equals(a.world())) return List.of();
        Player best = null;
        double bestDist = Double.MAX_VALUE;
        for (Map.Entry<UUID, Location> e : a.deadSpots().entrySet()) {
            if (m.member(e.getKey()).map(MatchMember::team).orElse(null) != by.team()) continue;
            Player p = Bukkit.getPlayer(e.getKey());
            Location spot = e.getValue();
            if (p == null || !spot.getWorld().equals(at.getWorld())) continue;
            double dist = spot.clone().add(0, 0.9, 0).distance(at);
            if (dist <= radius + 0.5 && dist < bestDist) {
                best = p;
                bestDist = dist;
            }
        }
        Player thrower0 = Bukkit.getPlayer(thrower);
        if (best == null || !a.revive(best, thrower0)) return List.of();
        net.kyori.adventure.text.Component line = dev.tactical.paper.hud.ChatStyle.line(dev.tactical.engine.pack.HudGlyphs.CHAT_CHECK,
                net.kyori.adventure.text.format.NamedTextColor.GREEN, net.kyori.adventure.text.Component.text()
                        .append(net.kyori.adventure.text.Component.text(best.getName(), dev.tactical.paper.hud.TeamStyle.color(by.team())))
                        .append(net.kyori.adventure.text.Component.text(" was revived by ", net.kyori.adventure.text.format.NamedTextColor.GRAY))
                        .append(net.kyori.adventure.text.Component.text(thrower0 == null ? "a teammate" : thrower0.getName(),
                                dev.tactical.paper.hud.TeamStyle.color(by.team()))).build());
        for (MatchMember mm : m.members()) {
            Player o = Bukkit.getPlayer(mm.uuid());
            if (o != null && mm.team() == by.team()) o.sendMessage(line);
        }
        return List.of(best);
    }

    // ------------------------------------------------------------------ defusing: hands busy, feet planted

    /** Defusing: no item use at all (utility, weapons, food, potions, bows, the shop). */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onUseWhileDefusing(PlayerInteractEvent e) {
        if (e.getAction() == org.bukkit.event.block.Action.PHYSICAL || !Defusing.is(e.getPlayer().getUniqueId())) return;
        e.setCancelled(true);
        e.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        e.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
        if (e.getItem() != null) Defusing.blocks(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onAttackWhileDefusing(io.papermc.paper.event.player.PrePlayerAttackEntityEvent e) {
        if (Defusing.blocks(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteractEntityWhileDefusing(org.bukkit.event.player.PlayerInteractEntityEvent e) {
        if (Defusing.is(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onShootWhileDefusing(org.bukkit.event.entity.EntityShootBowEvent e) {
        if (e.getEntity() instanceof Player p && Defusing.is(p.getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onConsumeWhileDefusing(PlayerItemConsumeEvent e) {
        if (Defusing.blocks(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onThrowWhileDefusing(com.destroystokyo.paper.event.player.PlayerLaunchProjectileEvent e) {
        if (Defusing.is(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    /** Defusing: no knockback at all (hits, explosions, anything). */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onKnockbackWhileDefusing(org.bukkit.event.entity.EntityKnockbackEvent e) {
        if (e.getEntity() instanceof Player p && Defusing.is(p.getUniqueId())) e.setCancelled(true);
    }

    /** Defusing: feet stay where they are (looking around is fine); letting go of sneak stops the defuse. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMoveWhileDefusing(PlayerMoveEvent e) {
        if (!Defusing.is(e.getPlayer().getUniqueId())) return;
        Location f = e.getFrom(), t = e.getTo();
        if (f.getX() == t.getX() && f.getY() == t.getY() && f.getZ() == t.getZ()) return;
        Location back = f.clone();
        back.setYaw(t.getYaw());
        back.setPitch(t.getPitch());
        e.setTo(back);
    }

    /** Dead players without a teammate to watch are held at their anchor (they may look around). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        MatchArena a = arenaOf(e.getPlayer()).orElse(null);
        if (a == null) return;
        UUID id = e.getPlayer().getUniqueId();
        if (!a.spectators().isSpectating(id) || a.spectators().target(id).isPresent()) return;
        if (e.getFrom().getX() != e.getTo().getX() || e.getFrom().getY() != e.getTo().getY() || e.getFrom().getZ() != e.getTo().getZ()) {
            Location back = e.getFrom().clone();
            back.setYaw(e.getTo().getYaw());
            back.setPitch(e.getTo().getPitch());
            e.setTo(back);
        }
    }

    private boolean debounce(Player p) {
        long now = System.currentTimeMillis();
        Long last = lastSpectatorInput.put(p.getUniqueId(), now);
        return last != null && now - last < 150;
    }

    private void logInput(Player p, String what) {
        if (config.general().logSpectatorInput()) log.info("[spectator-input] " + p.getName() + " " + what);
    }

}
