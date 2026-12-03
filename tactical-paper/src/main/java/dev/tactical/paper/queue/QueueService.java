package dev.tactical.paper.queue;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.engine.map.MapDefinition;
import dev.tactical.engine.map.MapPool;
import dev.tactical.engine.map.MapStatus;
import dev.tactical.engine.matchmaking.MatchmakingSolver;
import dev.tactical.engine.matchmaking.QueueGroup;
import dev.tactical.engine.mode.ModeRules;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.gui.Icons;
import dev.tactical.paper.gui.Menu;
import dev.tactical.paper.gui.MenuService;
import dev.tactical.paper.gui.MenuView;
import dev.tactical.paper.map.MapService;
import dev.tactical.paper.match.MatchService;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Matchmaking queues, one per mode ({@code /play}). Every second each queue is handed to the {@link MatchmakingSolver}:
 * a match starts only when two FULL teams can be formed (the mode's team size, 5v5), groups that queued together
 * (parties) stay on one team, and among the possible teams the ones closest in hidden rating ({@link MmrService}) are
 * picked. The map is a random selectable map of the mode's pool (the map vote replaces this later). Leaving, logging
 * out, joining a match some other way or not moving for 5 minutes (AFK) takes the whole group out of the queue.
 */
public final class QueueService implements Service, Listener {

    /** A queued group (solo player or party). */
    public record Entry(UUID id, String mode, List<UUID> players, long queuedAt) {
    }

    private final Plugin plugin;
    private final ConfigService config;
    private final MapService maps;
    private final MatchService matches;
    private final MmrService mmr;
    private final MenuService menus;
    private final Icons icons;
    private final Logger log;
    private final dev.tactical.paper.social.AfkService afk;
    /** mode -> entries in queue order. */
    private final Map<String, LinkedHashMap<UUID, Entry>> queues = new LinkedHashMap<>();
    private final Map<UUID, Entry> byPlayer = new java.util.HashMap<>();
    private BukkitTask task;

    public QueueService(Plugin plugin, ConfigService config, MapService maps, MatchService matches, MmrService mmr,
                        MenuService menus, Icons icons, dev.tactical.paper.social.AfkService afk, Logger log) {
        this.afk = afk;
        this.plugin = plugin;
        this.config = config;
        this.maps = maps;
        this.matches = matches;
        this.mmr = mmr;
        this.menus = menus;
        this.icons = icons;
        this.log = log;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        queues.clear();
        byPlayer.clear();
    }

    // ------------------------------------------------------------------ queries

    public Optional<Entry> entryOf(UUID player) {
        return Optional.ofNullable(byPlayer.get(player));
    }

    public int queuedPlayers(String mode) {
        int n = 0;
        for (Entry e : queues.getOrDefault(mode, new LinkedHashMap<>()).values()) n += e.players().size();
        return n;
    }

    /** Maps matchmaking may pick for a mode: enabled in the mode's pool, enabled, published and supporting the mode. */
    public List<String> selectableMaps(String mode) {
        MapPool pool = maps.poolForMode(mode).orElse(null);
        if (pool == null) return List.of();
        List<String> out = new ArrayList<>();
        pool.maps().forEach((id, on) -> {
            if (!on) return;
            MapDefinition m = maps.map(id).orElse(null);
            if (m != null && m.enabled() && m.status() == MapStatus.PUBLISHED && m.supportsMode(mode)) out.add(id);
        });
        return out;
    }

    /** Why a mode cannot be queued for right now, or empty if it can. */
    public Optional<String> unavailable(String mode) {
        if (config.mode(mode).isEmpty()) return Optional.of("Unknown mode '" + mode + "'.");
        if (selectableMaps(mode).isEmpty()) return Optional.of("No maps are available for this mode yet.");
        return Optional.empty();
    }

    // ------------------------------------------------------------------ joining and leaving

    /** Queues the player (alone). */
    public boolean join(Player p, String mode) {
        return joinGroup(List.of(p), mode, p);
    }

    /** Queues players together: they will always be on the same team. Moves them if already queued. */
    public boolean joinGroup(List<Player> group, String mode, Player feedback) {
        Optional<String> problem = unavailable(mode);
        if (problem.isPresent()) {
            feedback.sendMessage(Component.text(problem.get(), NamedTextColor.RED));
            return false;
        }
        ModeRules rules = config.mode(mode).orElseThrow();
        if (group.size() > rules.teamSize()) {
            feedback.sendMessage(Component.text("Groups of more than " + rules.teamSize() + " cannot queue for this mode.", NamedTextColor.RED));
            return false;
        }
        for (Player p : group) {
            if (matches.matchOf(p.getUniqueId()).isPresent()) {
                feedback.sendMessage(Component.text(p == feedback ? "You are already in a match." : p.getName() + " is in a match.", NamedTextColor.RED));
                return false;
            }
        }
        for (Player p : group) remove(p.getUniqueId(), false);
        afk.touch(feedback.getUniqueId());
        List<UUID> ids = group.stream().map(Player::getUniqueId).toList();
        Entry e = new Entry(UUID.randomUUID(), mode, ids, System.currentTimeMillis());
        add(e);
        Component name = modeName(mode);
        for (Player p : group) {
            p.sendMessage(Component.text("Queueing for ", NamedTextColor.GRAY).append(name.colorIfAbsent(NamedTextColor.WHITE))
                    .append(Component.text(". ", NamedTextColor.GRAY))
                    .append(Component.text("/play leave", NamedTextColor.WHITE)).append(Component.text(" to leave.", NamedTextColor.GRAY)));
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.4f);
        }
        menus.refreshWhere(m -> m instanceof QueueMenu);
        return true;
    }

    private void add(Entry e) {
        queues.computeIfAbsent(e.mode(), k -> new LinkedHashMap<>()).put(e.id(), e);
        for (UUID id : e.players()) byPlayer.put(id, e);
    }

    /** Takes the player's whole group out of the queue; returns whether they were queued. */
    public boolean leave(Player p) {
        Entry e = byPlayer.get(p.getUniqueId());
        if (e == null) return false;
        remove(p.getUniqueId(), false);
        for (UUID id : e.players()) {
            Player o = Bukkit.getPlayer(id);
            if (o == null) continue;
            o.sendMessage(Component.text(o == p ? "You left the queue." : p.getName() + " left the queue, so your group did too.",
                    NamedTextColor.GRAY));
            o.sendActionBar(Component.empty());
        }
        menus.refreshWhere(m -> m instanceof QueueMenu);
        return true;
    }

    private void remove(UUID player, boolean quiet) {
        Entry e = byPlayer.get(player);
        if (e == null) return;
        LinkedHashMap<UUID, Entry> q = queues.get(e.mode());
        if (q != null) q.remove(e.id());
        for (UUID id : e.players()) byPlayer.remove(id);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Entry entry = byPlayer.get(e.getPlayer().getUniqueId());
        if (entry == null) return;
        remove(e.getPlayer().getUniqueId(), true);
        for (UUID id : entry.players()) {
            Player o = Bukkit.getPlayer(id);
            if (o != null && o != e.getPlayer()) {
                o.sendMessage(Component.text(e.getPlayer().getName() + " logged out, so your group left the queue.", NamedTextColor.GRAY));
                o.sendActionBar(Component.empty());
            }
        }
    }

    // ------------------------------------------------------------------ matchmaking

    private void tick() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, LinkedHashMap<UUID, Entry>> q : queues.entrySet()) {
            // anyone who got into a match another way (or went offline) leaves with their group
            for (Entry e : List.copyOf(q.getValue().values())) {
                for (UUID id : e.players()) {
                    if (Bukkit.getPlayer(id) == null || matches.matchOf(id).isPresent()) {
                        remove(id, true);
                        break;
                    }
                }
            }
            // nobody moved for a while: out of the queue (the whole group), marked AFK for their friends
            for (Entry e : List.copyOf(q.getValue().values())) {
                UUID away = e.players().stream().filter(id -> afk.idleMillis(id) >= dev.tactical.paper.social.AfkService.QUEUE_AFK_MILLIS)
                        .findFirst().orElse(null);
                if (away == null) continue;
                remove(away, true);
                afk.markAfk(away);
                Player a = Bukkit.getPlayer(away);
                for (UUID id : e.players()) {
                    Player o = Bukkit.getPlayer(id);
                    if (o == null) continue;
                    o.sendActionBar(Component.empty());
                    o.sendMessage(Component.text(id.equals(away) ? "You were taken out of the queue for being AFK."
                            : (a == null ? "A group member" : a.getName()) + " is AFK, so your group left the queue.", NamedTextColor.RED));
                }
            }
            if (q.getValue().isEmpty()) continue;
            ModeRules rules = config.mode(q.getKey()).orElse(null);
            if (rules == null || selectableMaps(q.getKey()).isEmpty()) {
                for (Entry e : List.copyOf(q.getValue().values())) {
                    remove(e.players().getFirst(), true);
                    for (UUID id : e.players()) {
                        Player p = Bukkit.getPlayer(id);
                        if (p != null) p.sendMessage(Component.text("The queue for this mode closed.", NamedTextColor.RED));
                    }
                }
                continue;
            }
            boolean started;
            do {
                started = false;
                if (queuedPlayers(q.getKey()) >= rules.teamSize() * 2) started = tryStart(q.getKey(), rules, now);
            } while (started);
        }
        actionBars(now);
        menus.refreshWhere(m -> m instanceof QueueMenu);
    }

    private boolean tryStart(String mode, ModeRules rules, long now) {
        LinkedHashMap<UUID, Entry> q = queues.get(mode);
        List<QueueGroup> groups = new ArrayList<>();
        Map<UUID, Entry> byGroup = new java.util.HashMap<>();
        for (Entry e : q.values()) {
            List<Double> ratings = e.players().stream().map(id -> mmr.mmr(id, mode)).toList();
            groups.add(new QueueGroup(e.id(), e.players(), ratings, e.queuedAt()));
            byGroup.put(e.id(), e);
        }
        MatchmakingSolver.Result r;
        try {
            r = MatchmakingSolver.solve(groups, rules.teamSize(), now).orElse(null);
        } catch (RuntimeException ex) {
            log.log(Level.SEVERE, "[queue] matchmaking failed for " + mode, ex);
            return false;
        }
        if (r == null) return false;
        List<String> pool = selectableMaps(mode);
        String map = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        List<Entry> taken = new ArrayList<>();
        List<Player> teamA = new ArrayList<>();
        List<Player> teamB = new ArrayList<>();
        for (QueueGroup g : r.teamA()) collect(byGroup.get(g.id()), teamA, taken);
        for (QueueGroup g : r.teamB()) collect(byGroup.get(g.id()), teamB, taken);
        for (Entry e : taken) remove(e.players().getFirst(), true);
        log.info("[queue] " + mode + " match on " + map + ": average rating " + Math.round(r.averageA()) + " vs "
                + Math.round(r.averageB()) + " (" + teamA.size() + "v" + teamB.size() + ")");
        for (Player p : concat(teamA, teamB)) {
            p.sendActionBar(Component.empty());
            p.sendMessage(Component.text("Match found! ", NamedTextColor.GREEN, TextDecoration.BOLD)
                    .append(Component.text("Loading " + maps.map(map).map(MapDefinition::name).orElse(map) + "…", NamedTextColor.GRAY)
                            .decoration(TextDecoration.BOLD, false)));
            p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.8f, 1.6f);
            if (menus.openMenu(p).map(m -> m instanceof QueueMenu).orElse(false)) p.closeInventory();
        }
        matches.create(new MatchService.MatchRequest(mode, map, teamA, teamB, 0, false), Bukkit.getConsoleSender())
                .whenComplete((m, t) -> {
                    if (t == null) return;
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    log.warning("[queue] could not start the " + mode + " match: " + cause.getMessage());
                    // back into the queue with their original queue time; whoever caused it is dropped on the next tick
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        for (Entry e : taken) {
                            if (e.players().stream().allMatch(id -> !byPlayer.containsKey(id))) add(e);
                            for (UUID id : e.players()) {
                                Player p = Bukkit.getPlayer(id);
                                if (p != null) p.sendMessage(Component.text("The match could not start (" + cause.getMessage()
                                        + "). You are back in the queue.", NamedTextColor.RED));
                            }
                        }
                    });
                });
        return true;
    }

    private static void collect(Entry e, List<Player> team, List<Entry> taken) {
        taken.add(e);
        for (UUID id : e.players()) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) team.add(p);
        }
    }

    private static List<Player> concat(List<Player> a, List<Player> b) {
        List<Player> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    private void actionBars(long now) {
        for (Map.Entry<UUID, Entry> en : byPlayer.entrySet()) {
            Player p = Bukkit.getPlayer(en.getKey());
            if (p == null) continue;
            Entry e = en.getValue();
            long s = (now - e.queuedAt()) / 1000;
            int need = config.mode(e.mode()).map(r -> r.teamSize() * 2).orElse(10);
            p.sendActionBar(Component.text()
                    .append(Component.text("Queueing ", NamedTextColor.GRAY))
                    .append(modeName(e.mode()).colorIfAbsent(NamedTextColor.WHITE))
                    .append(Component.text("  " + String.format("%d:%02d", s / 60, s % 60), NamedTextColor.WHITE))
                    .append(Component.text("  " + Math.min(queuedPlayers(e.mode()), need) + "/" + need + " players", NamedTextColor.GRAY))
                    .build());
        }
    }

    private Component modeName(String mode) {
        return config.mode(mode).map(r -> MiniMessage.miniMessage().deserialize(r.displayName())).orElse(Component.text(mode));
    }

    // ------------------------------------------------------------------ command and menu

    /** {@code /play} (menu), {@code /play <mode>}, {@code /play leave}. */
    public LiteralCommandNode<CommandSourceStack> command() {
        return Commands.literal("play")
                .requires(src -> src.getExecutor() instanceof Player)
                .executes(ctx -> {
                    menus.open((Player) ctx.getSource().getExecutor(), new QueueMenu());
                    return 1;
                })
                .then(Commands.literal("leave").executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    if (!leave(p)) p.sendMessage(Component.text("You are not in a queue.", NamedTextColor.RED));
                    return 1;
                }))
                .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            for (String m : config.modes().keySet()) if (m.startsWith(b.getRemainingLowerCase())) b.suggest(m);
                            return b.buildFuture();
                        })
                        .executes(ctx -> {
                            Player p = (Player) ctx.getSource().getExecutor();
                            return join(p, StringArgumentType.getString(ctx, "mode")) ? 1 : 0;
                        }))
                .build();
    }

    final class QueueMenu extends Menu {
        @Override
        public Component title(Player viewer) {
            return Component.text("Play");
        }

        @Override
        public int rows() {
            return 3;
        }

        @Override
        public void render(Player viewer, MenuView view) {
            List<String> modes = new ArrayList<>(config.modes().keySet());
            int start = 13 - (modes.size() - 1); // centred in the middle row, one gap between
            Entry mine = byPlayer.get(viewer.getUniqueId());
            for (int i = 0; i < modes.size() && i < 5; i++) {
                String mode = modes.get(i);
                ModeRules rules = config.mode(mode).orElseThrow();
                Optional<String> problem = unavailable(mode);
                boolean queued = mine != null && mine.mode().equals(mode);
                List<Component> lore = new ArrayList<>();
                lore.add(Component.text(rules.teamSize() + "v" + rules.teamSize() + " · first to " + rules.roundsToWin() + " rounds",
                        NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
                lore.add(Component.text(queuedPlayers(mode) + " in queue", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
                lore.add(Component.empty());
                if (problem.isPresent()) {
                    lore.add(Component.text(problem.get(), NamedTextColor.RED).decoration(TextDecoration.ITALIC, false));
                } else if (queued) {
                    long s = (System.currentTimeMillis() - mine.queuedAt()) / 1000;
                    lore.add(Component.text("Queueing " + String.format("%d:%02d", s / 60, s % 60), NamedTextColor.GREEN)
                            .decoration(TextDecoration.ITALIC, false));
                    lore.add(Component.text("Click to leave the queue", NamedTextColor.YELLOW).decoration(TextDecoration.ITALIC, false));
                } else {
                    lore.add(Component.text("Click to queue", NamedTextColor.YELLOW).decoration(TextDecoration.ITALIC, false));
                }
                Component name = modeName(mode).colorIfAbsent(NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false);
                var icon = icons.icon(problem.isPresent() ? "queue.unavailable" : "queue.mode", name, lore);
                if (queued) icon.setData(io.papermc.paper.datacomponent.DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
                view.set(start + i * 2, icon, click -> {
                    if (problem.isPresent()) return;
                    if (queued) leave(viewer);
                    else join(viewer, mode);
                    menus.refresh(viewer);
                });
            }
        }
    }
}
