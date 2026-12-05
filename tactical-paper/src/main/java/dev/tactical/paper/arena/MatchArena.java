package dev.tactical.paper.arena;

import dev.tactical.engine.geo.SpawnPoint;
import dev.tactical.engine.map.Barrier;
import dev.tactical.engine.map.MapDefinition;
import dev.tactical.engine.match.EliminationCause;
import dev.tactical.engine.match.MatchFlow;
import dev.tactical.engine.match.MatchFlowEvent;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.record.EventTypes;
import dev.tactical.engine.record.RecordingSink;
import dev.tactical.engine.team.Side;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.lobby.LobbyService;
import dev.tactical.paper.map.BlockJournal;
import dev.tactical.paper.map.MapEditorService;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * The physical side of one match: its private world instance, spawns, barriers, round reset, boundaries,
 * deaths → spectating, the bomb, and position sampling for recordings. Subscribes to the match's event bus and
 * is ticked by the engine (so a paused match freezes it automatically).
 */
public final class MatchArena {

    private final GameMatch match;
    private final MatchFlow flow;
    private final MapDefinition map;
    private final World world;
    private final BlockJournal journal;
    private final BombController bomb;
    private final SpectatorController spectators;
    private final LobbyService lobby;
    /** Gives a player their kit's base kit (set by the item service). */
    private final java.util.function.BiConsumer<Player, String> equipper;
    private final int positionInterval;
    private final Logger log;
    private long ticks;

    public MatchArena(GameMatch match, MapDefinition map, World world, LobbyService lobby, NamespacedKey itemKey,
                      java.util.function.BiConsumer<Player, String> equipper, int positionInterval, Logger log) {
        this.match = match;
        this.flow = match.flow();
        this.map = map;
        this.world = world;
        this.journal = new BlockJournal(world);
        dev.tactical.engine.geo.SpawnPoint bombSpawn = map.bombSpawn() != null ? map.bombSpawn()
                : map.attackerSpawns().isEmpty() ? null : map.attackerSpawns().get(0);
        this.bomb = new BombController(match, world, map.sites(), itemKey,
                bombSpawn == null ? world.getSpawnLocation() : new Location(world, bombSpawn.x(), bombSpawn.y(), bombSpawn.z()),
                map.bounds(), map.voidY());
        this.bomb.setConstructionBreaker(b -> isPlaced(b) && breakPlaced(b)); // planting on construction blocks
        this.spectators = new SpectatorController(match);
        this.lobby = lobby;
        this.equipper = equipper;
        this.positionInterval = positionInterval;
        this.log = log;
        match.bus().subscribe(MatchFlowEvent.class, this::onEvent);
        flow.addTickable(f -> tick());
    }

    public World world() {
        return world;
    }

    public MapDefinition map() {
        return map;
    }

    public BombController bomb() {
        return bomb;
    }

    public SpectatorController spectators() {
        return spectators;
    }

    /** Moves every online participant into the instance at their spawn. Called once the world is loaded. */
    public void start() {
        scanStructureVoids();
        for (Player p : match.onlinePlayers()) placeAtSpawn(p);
        sendPlayerBarriers();
    }

    // ------------------------------------------------------------------ structure voids = player-only walls

    /** Structure voids in the map: players cannot walk through them (utility and arrows fly through). */
    private final java.util.Set<Long> structureVoids = new java.util.HashSet<>();
    private final Map<io.papermc.paper.math.Position, org.bukkit.block.data.BlockData> barrierView = new java.util.HashMap<>();

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    private void scanStructureVoids() {
        structureVoids.clear();
        barrierView.clear();
        if (map.bounds() == null) return;
        var min = map.bounds().min();
        var max = map.bounds().max();
        int minY = Math.max(world.getMinHeight(), min.y()), maxY = Math.min(world.getMaxHeight() - 1, max.y());
        org.bukkit.block.data.BlockData barrier = org.bukkit.Material.BARRIER.createBlockData();
        for (int cx = min.x() >> 4; cx <= max.x() >> 4; cx++) {
            for (int cz = min.z() >> 4; cz <= max.z() >> 4; cz++) {
                org.bukkit.ChunkSnapshot snap = world.getChunkAt(cx, cz).getChunkSnapshot(false, false, false);
                for (int lx = 0; lx < 16; lx++) {
                    int x = (cx << 4) + lx;
                    if (x < min.x() || x > max.x()) continue;
                    for (int lz = 0; lz < 16; lz++) {
                        int z = (cz << 4) + lz;
                        if (z < min.z() || z > max.z()) continue;
                        for (int y = minY; y <= maxY; y++) {
                            if (snap.getBlockType(lx, y, lz) != org.bukkit.Material.STRUCTURE_VOID) continue;
                            structureVoids.add(key(x, y, z));
                            barrierView.put(io.papermc.paper.math.Position.block(x, y, z), barrier);
                        }
                    }
                }
            }
        }
        if (!structureVoids.isEmpty()) log.info("[match=" + match.id() + "] " + structureVoids.size() + " structure voids act as player walls");
    }

    /** Players' clients see the structure voids as barriers, so they collide with them smoothly. */
    private void sendPlayerBarriers() {
        if (barrierView.isEmpty()) return;
        for (Player p : match.onlinePlayers()) if (p.getWorld().equals(world)) p.sendMultiBlockChange(barrierView);
    }

    /** Whether a player standing at {@code to} would be inside a structure void (their 0.6 x 1.8 box). */
    public boolean blocksPlayer(Location to) {
        if (structureVoids.isEmpty() || !to.getWorld().equals(world)) return false;
        double x = to.getX(), y = to.getY(), z = to.getZ();
        for (int bx = (int) Math.floor(x - 0.3); bx <= (int) Math.floor(x + 0.3 - 1e-6); bx++) {
            for (int by = (int) Math.floor(y); by <= (int) Math.floor(y + 1.8 - 1e-6); by++) {
                for (int bz = (int) Math.floor(z - 0.3); bz <= (int) Math.floor(z + 0.3 - 1e-6); bz++) {
                    if (structureVoids.contains(key(bx, by, bz))) return true;
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ events

    private void onEvent(MatchFlowEvent event) {
        switch (event) {
            case MatchFlowEvent.RoundStarted e -> startRound();
            case MatchFlowEvent.KitSelectionOpened e -> { // match start, halftime, sudden death: a clean map first
                placed.clear();
                clearLeftovers();
                journal.restoreAll();
                respawnAll();
            }
            case MatchFlowEvent.RoundLive e -> {
                int removed = removeBarriers();
                world.playSound(world.getSpawnLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 0f, 1f);
                for (Player p : match.onlinePlayers()) p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 1f, 1f);
                if (removed > 0) log.fine("[match=" + match.id() + "] removed " + removed + " barrier blocks");
            }
            case MatchFlowEvent.RoundEnded e -> {
                siteOutlines.hide();
                bomb.onRoundEnd();
            }
            case MatchFlowEvent.BombPlanted e -> siteOutlines.hide(); // the sites are done
            case MatchFlowEvent.PlayerEliminated e -> onEliminated(e.victim());
            case MatchFlowEvent.BombDetonated e -> bomb.onDetonated();
            case MatchFlowEvent.PlayerReconnected e -> {
                Player p = Bukkit.getPlayer(e.player());
                if (p != null) {
                    Location anchor = spawnFor(e.player(), 0);
                    dev.tactical.paper.core.Teleports.to(p, anchor);
                    spectators.onEliminated(p, anchor);
                }
            }
            case MatchFlowEvent.PlayerDisconnected e -> {
                if (bomb.carrier().filter(e.player()::equals).isPresent()) bomb.dropFromCarrier("carrier_disconnected");
            }
            default -> { }
        }
    }

    /**
     * The 7 s after a round (ROUND_END) players walk around freely; when the next round starts, everything the last
     * one left behind goes: placed blocks (journal), weapon drops, arrows, lit TNT, clouds, falling blocks and items
     * on the ground (map pickups and the bomb are handled by their own code).
     */
    private void clearLeftovers() {
        weaponDrops().clear();
        for (org.bukkit.entity.Entity e : List.copyOf(world.getEntities())) {
            boolean junk = e instanceof org.bukkit.entity.AbstractArrow || e instanceof org.bukkit.entity.TNTPrimed
                    || e instanceof org.bukkit.entity.AreaEffectCloud || e instanceof org.bukkit.entity.FallingBlock
                    || e instanceof org.bukkit.entity.ThrowableProjectile
                    || e instanceof org.bukkit.entity.Item it && !isPickup(it) && !bomb.isBombItem(it.getItemStack());
            if (junk) e.remove();
        }
    }

    private void startRound() {
        placed.clear();
        clearLeftovers();
        int restored = journal.restoreAll();
        siteOutlines.show(world, map.sites().values());
        if (restored > 0) {
            match.recorder().record(EventTypes.BLOCK_CHANGE, List.of(), null, Map.of("action", "round_reset", "blocks", restored));
        }
        spectators.reset();
        for (Player p : match.onlinePlayers()) {
            if (flow.participant(p.getUniqueId()).map(Participant::active).orElse(false)) placeAtSpawn(p);
        }
        bomb.onRoundStart();
        spawnPickups();
    }

    /**
     * Kit selection (start, halftime, sudden death): everyone - including players who died last round - is brought
     * back to their spawn, alive, so they can right-click to (re)open the kit menu.
     */
    private void respawnAll() {
        spectators.reset();
        for (Player p : match.onlinePlayers()) {
            if (match.isMember(p.getUniqueId())) placeAtSpawn(p, false); // empty inventory while picking kits
        }
    }

    // ------------------------------------------------------------------ pickups

    private long tickCount;
    private final List<org.bukkit.entity.Item> pickups = new ArrayList<>();
    /** Name label above each pickup still lying on the map (same order as {@link #pickups}). */
    private final List<org.bukkit.entity.TextDisplay> pickupLabels = new ArrayList<>();
    private final NamespacedKey pickupKey = new NamespacedKey("tactical", "pickup");

    /** (Re)spawns the map's pickup items: never despawn or merge, pick-up straight away, only by alive players. */
    private void spawnPickups() {
        removePickups();
        for (var k : map.pickups()) {
            ItemStack item = parseItem(k.item() + ":" + k.amount());
            if (item == null) {
                log.warning("[match=" + match.id() + "] map " + map.id() + ": unknown pickup item '" + k.item() + "'");
                continue;
            }
            ItemStack prepared = dev.tactical.paper.shop.MatchShop.prepare(item);
            Location at = new Location(world, k.x(), k.y(), k.z());
            pickups.add(world.dropItem(at, prepared, i -> {
                i.setVelocity(new org.bukkit.util.Vector());
                i.setPickupDelay(0);
                i.setUnlimitedLifetime(true);
                i.setCanMobPickup(false);
                i.setPersistent(false);
                i.getPersistentDataContainer().set(pickupKey, org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
            }));
            net.kyori.adventure.text.Component name = prepared.effectiveName().colorIfAbsent(net.kyori.adventure.text.format.NamedTextColor.WHITE);
            if (prepared.getAmount() > 1) {
                name = name.append(net.kyori.adventure.text.Component.text(" x" + prepared.getAmount(),
                        net.kyori.adventure.text.format.NamedTextColor.GRAY));
            }
            pickupLabels.add(itemLabel(at.clone().add(0, 0.85, 0), name));
        }
    }

    /** Name label above an item on the ground: billboard centre, no shadow, faint background. */
    private org.bukkit.entity.TextDisplay itemLabel(Location at, net.kyori.adventure.text.Component text) {
        return world.spawn(at, org.bukkit.entity.TextDisplay.class, t -> {
            t.text(text);
            t.setBillboard(org.bukkit.entity.Display.Billboard.CENTER);
            t.setPersistent(false);
            t.setShadowed(false);
            t.setDefaultBackground(false);
            t.setBackgroundColor(org.bukkit.Color.fromARGB(0x40000000));
        });
    }

    /** Labels follow their item (it may settle after spawning) and go when it is picked up; crit sparks pulse. */
    private void tickPickups() {
        for (int k = 0; k < pickups.size() && k < pickupLabels.size(); k++) {
            org.bukkit.entity.Item item = pickups.get(k);
            org.bukkit.entity.TextDisplay label = pickupLabels.get(k);
            if (label == null) continue;
            if (!item.isValid()) {
                if (label.isValid()) label.remove();
                pickupLabels.set(k, null);
                continue;
            }
            Location want = item.getLocation().add(0, 0.85, 0);
            if (label.getLocation().distanceSquared(want) > 0.0025) label.teleport(want);
            if (tickCount % 10 == 0) {
                world.spawnParticle(org.bukkit.Particle.CRIT, item.getLocation().add(0, 0.35, 0), 6, 0.15, 0.15, 0.15, 0.12);
            }
        }
    }

    private void removePickups() {
        for (org.bukkit.entity.Item i : pickups) if (i.isValid()) i.remove();
        pickups.clear();
        for (org.bukkit.entity.TextDisplay t : pickupLabels) if (t != null && t.isValid()) t.remove();
        pickupLabels.clear();
    }

    /** True if the item entity is one of this match's map pickups. */
    public boolean isPickup(org.bukkit.entity.Item item) {
        return item.getPersistentDataContainer().has(pickupKey);
    }

    private int removeBarriers() {
        int n = 0;
        List<Map<String, Object>> changed = new ArrayList<>();
        for (Barrier b : map.barriers()) {
            int before = n;
            for (var pos : b.region()) {
                Block blk = world.getBlockAt(pos.x(), pos.y(), pos.z());
                if (MapEditorService.removableBarrierBlock(blk, b) && journal.set(pos, Material.AIR.createBlockData())) n++;
            }
            changed.add(Map.of("barrier", b.name(), "blocks", n - before));
        }
        if (n > 0) {
            match.recorder().record(EventTypes.BLOCK_CHANGE, List.of(), null, Map.of("action", "barriers_removed", "barriers", changed));
        }
        return n;
    }

    /** Dead players of {@code team} who are spectating, with where they died. */
    public Map<UUID, Location> deadSpots() {
        return spectators.deathSpots();
    }

    /**
     * Brings a dead player back where they died (revive potion): alive again, full health, their utility as they
     * died with it, and their melee / ranged weapon only if it is still lying where they died (taken back from the
     * ground); a weapon someone picked up is gone.
     */
    /** Told about every revive (the shop gives the player their purchases back). */
    public static volatile java.util.function.Consumer<Player> onRevived = p -> { };

    public boolean revive(Player p, Player by) {
        UUID id = p.getUniqueId();
        Location at = spectators.anchor(id).orElse(null);
        if (at == null || !flow.revive(id)) return false;
        onRevived.accept(p);
        spectators.revived(id);
        org.bukkit.inventory.PlayerInventory inv = p.getInventory();
        java.util.EnumSet<WeaponDrops.Kind> kept = java.util.EnumSet.noneOf(WeaponDrops.Kind.class);
        for (int s = 0; s <= 40; s++) {
            WeaponDrops.Kind k = WeaponDrops.kindOf(inv.getItem(s));
            if (k == null) continue;
            if (!kept.contains(k) && weaponDrops().reclaim(id, k)) kept.add(k);
            else inv.setItem(s, null); // taken by someone else (or a second copy)
        }
        p.setSpectatorTarget(null);
        Location to = at.clone();
        to.setYaw(p.getLocation().getYaw());
        to.setPitch(0);
        dev.tactical.paper.core.Teleports.to(p, to);
        LobbyService.resetPlayer(p, GameMode.ADVENTURE); // full health, no leftover effects
        world.playSound(to, Sound.ITEM_TOTEM_USE, SoundCategory.PLAYERS, 0.8f, 1.2f);
        world.spawnParticle(org.bukkit.Particle.TOTEM_OF_UNDYING, to.clone().add(0, 1, 0), 40, 0.4, 0.8, 0.4, 0.3);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("player", id);
        if (by != null) d.put("by", by.getUniqueId());
        d.put("location", BombController.loc(to));
        match.recorder().record("REVIVE", List.of(id), match.member(id).map(MatchMember::team).orElse(null), d);
        return true;
    }

    private void onEliminated(UUID victim) {
        if (bomb.carrier().filter(victim::equals).isPresent()) bomb.dropFromCarrier("carrier_eliminated");
        Player p = Bukkit.getPlayer(victim);
        if (p == null || !p.getWorld().equals(world)) return;
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_PLAYER_HURT, 1f, 0.6f);
        Location anchor = p.getLocation();
        if (p.getLocation().getY() < map.voidY() + 2 || (map.bounds() != null && !map.bounds().contains(p.getX(), p.getY(), p.getZ()))) {
            anchor = spawnFor(victim, 0); // fell out: don't leave them hovering in the void
        }
        dev.tactical.paper.item.CustomEffects.clearOnDeath(p);
        spectators.onEliminated(p, anchor);
    }

    // ------------------------------------------------------------------ tick

    private void tick() {
        ticks++;
        bomb.tick();
        tickCount++;
        tickPickups();
        if (ticks % 10 == 0 && flow.state().isRoundActive()) checkBounds();
        if (ticks % positionInterval == 0) recordPositions();
        if (ticks % 40 == 0) sendPlayerBarriers(); // block updates and chunk resends overwrite the client-side barriers
        tickFootsteps();
        if (ticks % 2 == 0) weaponDrops().tick();
    }

    /** Blocks walked per footstep (the game's own rhythm: 0.6 x distance per step unit). */
    private static final double STEP_DISTANCE = 1.0 / 0.6;
    /** Volume of the extra footstep (the game's own is about 0.15): loud enough to hear players coming. */
    private static final float STEP_VOLUME = 0.55f;
    private final Map<UUID, double[]> steps = new java.util.HashMap<>(); // last x, last z, distance since the last step

    /** Louder footsteps for players walking or running on the ground; crouching players stay quiet. */
    private void tickFootsteps() {
        for (Player p : match.onlinePlayers()) {
            if (!p.getWorld().equals(world) || !flow.participant(p.getUniqueId()).map(Participant::active).orElse(false)) {
                steps.remove(p.getUniqueId());
                continue;
            }
            Location l = p.getLocation();
            double[] s = steps.computeIfAbsent(p.getUniqueId(), k -> new double[]{l.getX(), l.getZ(), 0});
            double d = Math.hypot(l.getX() - s[0], l.getZ() - s[1]);
            s[0] = l.getX();
            s[1] = l.getZ();
            if (d > 2) continue; // teleported
            if (p.isSneaking() || !p.isOnGround() || p.isSwimming() || p.isInsideVehicle()) continue;
            s[2] += d;
            if (s[2] < STEP_DISTANCE) continue;
            s[2] = 0;
            org.bukkit.block.Block under = l.clone().subtract(0, 0.2, 0).getBlock();
            if (under.isPassable()) continue;
            org.bukkit.SoundGroup g = under.getBlockSoundGroup();
            world.playSound(l, g.getStepSound(), org.bukkit.SoundCategory.PLAYERS, STEP_VOLUME * g.getVolume(), g.getPitch());
        }
    }

    private void checkBounds() {
        for (Player p : match.onlinePlayers()) {
            if (!flow.participant(p.getUniqueId()).map(Participant::active).orElse(false)) continue;
            if (!p.getWorld().equals(world)) {
                flow.eliminate(p.getUniqueId(), null, EliminationCause.OUT_OF_BOUNDS);
                continue;
            }
            boolean outside = p.getY() < map.voidY() || (map.bounds() != null && !map.bounds().contains(p.getX(), p.getY(), p.getZ()));
            if (outside) flow.eliminate(p.getUniqueId(), null, EliminationCause.OUT_OF_BOUNDS);
        }
    }

    private void recordPositions() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Player p : world.getPlayers()) {
            if (!match.isMember(p.getUniqueId())) continue;
            Location l = p.getLocation();
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", p.getUniqueId());
            r.put("x", Math.round(l.getX() * 100) / 100.0);
            r.put("y", Math.round(l.getY() * 100) / 100.0);
            r.put("z", Math.round(l.getZ() * 100) / 100.0);
            r.put("yaw", Math.round(l.getYaw() * 10) / 10.0);
            r.put("pitch", Math.round(l.getPitch() * 10) / 10.0);
            r.put("hp", Math.round(p.getHealth() * 10) / 10.0);
            r.put("alive", flow.participant(p.getUniqueId()).map(Participant::active).orElse(false));
            if (p.isSneaking()) r.put("sneak", true);
            rows.add(r);
        }
        if (!rows.isEmpty()) {
            match.recorder().record(EventTypes.SNAPSHOT_POSITIONS, List.of(), null, Map.of("players", rows), "OK", RecordingSink.Priority.LOW);
        }
    }

    // ------------------------------------------------------------------ placement

    private void placeAtSpawn(Player p) {
        placeAtSpawn(p, true);
    }

    private void placeAtSpawn(Player p, boolean equipKit) {
        int index = indexOnSide(p.getUniqueId());
        dev.tactical.paper.core.Teleports.to(p, spawnFor(p.getUniqueId(), index));
        // the item held on the cursor and the 2x2 crafting grid are not part of the inventory: empty them first,
        // or closing the inventory puts them back (items carried into the next round)
        p.setItemOnCursor(null);
        if (p.getOpenInventory().getTopInventory().getType() == org.bukkit.event.inventory.InventoryType.CRAFTING) {
            p.getOpenInventory().getTopInventory().clear();
        }
        p.closeInventory();
        p.setItemOnCursor(null);
        LobbyService.resetPlayer(p, GameMode.ADVENTURE);
        p.getInventory().clear();
        equipper.accept(p, equipKit ? flow.participant(p.getUniqueId()).map(Participant::currentKit).orElse(null) : null);
    }

    private int indexOnSide(UUID id) {
        TeamId team = match.member(id).map(MatchMember::team).orElse(TeamId.A);
        int i = 0;
        for (MatchMember m : match.members()) {
            if (m.uuid().equals(id)) return i;
            if (m.team() == team) i++;
        }
        return 0;
    }

    private final SiteOutlines siteOutlines = new SiteOutlines();
    private WeaponDrops weaponDrops;

    /** Weapons dropped by eliminated players this round. */
    public WeaponDrops weaponDrops() {
        if (weaponDrops == null) weaponDrops = new WeaponDrops(world);
        return weaponDrops;
    }

    /** Blocks players placed this round (construction blocks, cobwebs): the only blocks they may break. */
    private final java.util.Set<dev.tactical.engine.geo.BlockPos> placed = new java.util.HashSet<>();

    /** Places a player block (journaled: the next round's reset removes it). */
    public boolean placeBlock(Block b, org.bukkit.block.data.BlockData data) {
        dev.tactical.engine.geo.BlockPos pos = dev.tactical.engine.geo.BlockPos.of(b.getX(), b.getY(), b.getZ());
        if (!journal.set(pos, data)) return false;
        placed.add(pos);
        return true;
    }

    /** A player block vanilla is about to place: journals what it replaces. */
    public boolean notePlaced(Block b, org.bukkit.block.data.BlockData replaced) {
        dev.tactical.engine.geo.BlockPos pos = dev.tactical.engine.geo.BlockPos.of(b.getX(), b.getY(), b.getZ());
        if (!journal.record(pos, replaced)) return false;
        placed.add(pos);
        return true;
    }

    public boolean isPlaced(Block b) {
        return placed.contains(dev.tactical.engine.geo.BlockPos.of(b.getX(), b.getY(), b.getZ()));
    }

    /** Removes a player-placed block (no drops, no silverfish). */
    public boolean breakPlaced(Block b) {
        if (!placed.remove(dev.tactical.engine.geo.BlockPos.of(b.getX(), b.getY(), b.getZ()))) return false;
        return clearBlock(b);
    }

    public GameMatch gameMatch() {
        return match;
    }

    /** Removes a block during the match (journaled: the map reset puts it back). */
    public boolean clearBlock(Block b) {
        return journal.set(dev.tactical.engine.geo.BlockPos.of(b.getX(), b.getY(), b.getZ()), Material.AIR.createBlockData());
    }

    Location spawnFor(UUID id, int index) {
        TeamId team = match.member(id).map(MatchMember::team).orElse(TeamId.A);
        List<SpawnPoint> spawns = flow.sideOf(team) == Side.ATTACKERS ? map.attackerSpawns() : map.defenderSpawns();
        if (spawns.isEmpty()) return world.getSpawnLocation();
        SpawnPoint s = spawns.get(Math.floorMod(index, spawns.size()));
        return new Location(world, s.x(), s.y(), s.z(), s.yaw(), s.pitch());
    }

    public static ItemStack parseItem(String spec) {
        String[] parts = spec.split(":");
        String id = parts[0].toLowerCase(Locale.ROOT);
        NamespacedKey key = id.contains("/") ? null : NamespacedKey.minecraft(id);
        var type = key == null ? null : Registry.ITEM.get(key);
        if (type == null) return null;
        int amount = 1;
        if (parts.length > 1) {
            try {
                amount = Math.max(1, Math.min(64, Integer.parseInt(parts[1])));
            } catch (NumberFormatException ignored) {
                // keep 1
            }
        }
        return type.createItemStack(amount);
    }

    // ------------------------------------------------------------------ teardown

    /** Moves everyone out of the instance (participants and anyone else) and removes match entities. */
    public void evacuate() {
        siteOutlines.hide();
        bomb.removeEntities();
        removePickups();
        for (Player p : List.copyOf(world.getPlayers())) {
            try {
                // setSpectatorTarget throws for players who are not spectators (i.e. everyone still alive).
                if (p.getGameMode() == GameMode.SPECTATOR) p.setSpectatorTarget(null);
                lobby.sendToLobby(p);
            } catch (RuntimeException e) {
                log.log(java.util.logging.Level.SEVERE, "[match=" + match.id() + "] could not return " + p.getName() + " to the lobby", e);
                dev.tactical.paper.core.Teleports.to(p, lobby.spawn()); // never leave anyone in a world that is about to be deleted
            }
        }
    }

    public Optional<Location> spectatorAnchor(UUID viewer) {
        return spectators.anchor(viewer);
    }
}
