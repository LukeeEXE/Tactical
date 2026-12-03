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
import org.bukkit.inventory.ItemStack;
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

    /** Who queues when a player presses PLAY: the players, or a reason why they cannot. */
    public record Group(List<Player> players, String refusal) {
    }

    private java.util.function.Function<Player, Group> groups = p -> new Group(List.of(p), null);

    /** Parties: decides who queues with a player (set by the party service). */
    public void setGroups(java.util.function.Function<Player, Group> groups) {
        this.groups = groups;
    }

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

    /** The admin-only fast 'test' mode is never offered for matchmaking. */
    public static final String TEST_MODE = "test";

    /** Modes players can queue for (shown in the Play menu): every mode but the fast test mode. */
    public List<String> playableModes() {
        List<String> out = new ArrayList<>(config.modes().keySet());
        out.remove(TEST_MODE);
        return out;
    }

    /** Why a mode cannot be queued for right now, or empty if it can. */
    public Optional<String> unavailable(String mode) {
        if (config.mode(mode).isEmpty() || mode.equals(TEST_MODE)) return Optional.of("Unknown mode '" + mode + "'.");
        if (selectableMaps(mode).isEmpty()) return Optional.of("No maps are available for this mode yet.");
        return Optional.empty();
    }

    // ------------------------------------------------------------------ joining and leaving

    /** Queues the player, with their party when they lead one. */
    public boolean join(Player p, String mode) {
        Group g = groups.apply(p);
        if (g.refusal() != null) {
            p.sendMessage(Component.text(g.refusal(), NamedTextColor.RED));
            return false;
        }
        return joinGroup(g.players(), mode, p);
    }

    /** Takes the player's whole group out of the queue, telling everyone in it why. */
    public void cancel(UUID player, String reason) {
        Entry e = byPlayer.get(player);
        if (e == null) return;
        remove(player, true);
        for (UUID id : e.players()) {
            Player o = Bukkit.getPlayer(id);
            if (o == null) continue;
            o.sendActionBar(Component.empty());
            o.sendMessage(Component.text(reason, NamedTextColor.GRAY));
        }
        menus.refreshWhere(m -> m instanceof QueueMenu);
    }

    public void openMenu(Player p) {
        menus.open(p, new QueueMenu());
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
                    openMenu((Player) ctx.getSource().getExecutor());
                    return 1;
                })
                .then(Commands.literal("leave").executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    if (!leave(p)) p.sendMessage(Component.text("You are not in a queue.", NamedTextColor.RED));
                    return 1;
                }))
                .then(Commands.argument("mode", StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            for (String m : playableModes()) if (m.startsWith(b.getRemainingLowerCase())) b.suggest(m);
                            return b.buildFuture();
                        })
                        .executes(ctx -> {
                            Player p = (Player) ctx.getSource().getExecutor();
                            return join(p, StringArgumentType.getString(ctx, "mode")) ? 1 : 0;
                        }))
                .build();
    }

    /**
     * The Play screen: header (right arrow icon, "PLAY"), the panel with the mode's logo in the big box (arrows on
     * either side cycle the modes) and the PLAY button in the box under it (LEAVE while queued for that mode, grey
     * when the mode cannot be queued), plain footer. The player's own items are hidden while it is open.
     */
    final class QueueMenu extends Menu {
        private static final int LEFT = 19, RIGHT = 25, LOGO = 22, BUTTON = 40;
        private static final int[] BUTTON_SLOTS = {38, 39, 40, 41, 42};
        private int index = -1;

        @Override
        public Component title(Player viewer) {
            net.kyori.adventure.key.Key font = net.kyori.adventure.key.Key.key("tactical", "gui_shop");
            java.util.function.Function<Character, Component> glyph = c -> Component.text(String.valueOf(c)).font(font);
            return Component.text()
                    .append(dev.tactical.paper.hud.TextOffsets.space(-8))                          // x 0
                    .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_SHOP_HEADER))     // 176 + 1
                    .append(dev.tactical.paper.hud.TextOffsets.space(-177 + 6))                    // x 6
                    .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_PLAY_BODY))       // 164 + 1
                    .append(dev.tactical.paper.hud.TextOffsets.space(-165 - 6))                    // x 0
                    .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_PLAY_FOOTER))     // 176 + 1
                    .append(dev.tactical.paper.hud.TextOffsets.space(-177 + 7))                    // x 7: icon box
                    .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_PLAY_ICON))       // 16 + 1
                    .append(dev.tactical.paper.hud.TextOffsets.space(37 - 7 - 17))                 // x 37
                    .append(Component.text("PLAY", net.kyori.adventure.text.format.TextColor.color(0xE4E8FA))
                            .font(net.kyori.adventure.key.Key.key("tactical", "pinch_up_14")))
                    .build()
                    .color(NamedTextColor.WHITE)
                    .shadowColor(net.kyori.adventure.text.format.ShadowColor.none());
        }

        @Override
        public int rows() {
            return 6;
        }

        @Override
        public void onOpen(Player viewer) {
            dev.tactical.paper.item.SmokeVeil.cover(viewer, 54);
        }

        @Override
        public void onClose(Player viewer) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (viewer.isOnline()) dev.tactical.paper.item.SmokeVeil.uncover(viewer);
            });
        }

        private ItemStack model(String model, Component name, List<Component> lore) {
            ItemStack i = icons.icon("queue.mode", name.decoration(TextDecoration.ITALIC, false), lore);
            i.setData(io.papermc.paper.datacomponent.DataComponentTypes.ITEM_MODEL, net.kyori.adventure.key.Key.key("tactical", model));
            return i;
        }

        private ItemStack hidden(String model) {
            ItemStack i = model(model, Component.empty(), List.of());
            i.setData(io.papermc.paper.datacomponent.DataComponentTypes.TOOLTIP_DISPLAY,
                    io.papermc.paper.datacomponent.item.TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
            return i;
        }

        private static Component line(String s, net.kyori.adventure.text.format.TextColor c) {
            return Component.text(s, c).decoration(TextDecoration.ITALIC, false);
        }

        @Override
        public void render(Player viewer, MenuView view) {
            List<String> modes = playableModes();
            if (modes.isEmpty()) return;
            Entry mine = byPlayer.get(viewer.getUniqueId());
            if (index < 0) index = mine != null && modes.contains(mine.mode()) ? modes.indexOf(mine.mode()) : 0;
            index = Math.floorMod(index, modes.size());
            String mode = modes.get(index);
            ModeRules rules = config.mode(mode).orElseThrow();
            Optional<String> problem = unavailable(mode);
            boolean queued = mine != null && mine.mode().equals(mode);

            List<Component> info = new ArrayList<>();
            info.add(line(rules.teamSize() + "v" + rules.teamSize() + " · first to " + rules.roundsToWin() + " rounds", NamedTextColor.GRAY));
            info.add(line(queuedPlayers(mode) + " in queue", NamedTextColor.GRAY));
            if (problem.isPresent()) info.add(line(problem.get(), NamedTextColor.RED));
            Component name = modeName(mode).colorIfAbsent(NamedTextColor.WHITE);
            view.set(LOGO, model("mode_logo_" + mode, name, info), click -> { });

            if (modes.size() > 1) {
                String prev = modes.get(Math.floorMod(index - 1, modes.size())), next = modes.get(Math.floorMod(index + 1, modes.size()));
                view.set(LEFT, model("play_arrow_left", line("Previous mode", NamedTextColor.WHITE),
                        List.of(modeName(prev).colorIfAbsent(NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false))), click -> cycle(viewer, -1));
                view.set(RIGHT, model("play_arrow_right", line("Next mode", NamedTextColor.WHITE),
                        List.of(modeName(next).colorIfAbsent(NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false))), click -> cycle(viewer, 1));
            }

            String button = problem.isPresent() ? "play_button_disabled" : queued ? "play_button_leave" : "play_button";
            List<Component> lore = new ArrayList<>();
            Component title;
            if (problem.isPresent()) {
                title = line("Unavailable", NamedTextColor.RED);
                lore.add(line(problem.get(), NamedTextColor.GRAY));
            } else if (queued) {
                long secs = (System.currentTimeMillis() - mine.queuedAt()) / 1000;
                title = line("Leave the queue", NamedTextColor.RED);
                lore.add(line("Queueing for " + String.format("%d:%02d", secs / 60, secs % 60), NamedTextColor.GRAY));
            } else {
                title = Component.text().decoration(TextDecoration.ITALIC, false)
                        .append(line("Queue for ", NamedTextColor.GREEN)).append(name).build();
                if (mine != null) lore.add(line("Leaves your current queue", NamedTextColor.GRAY));
            }
            for (int slot : BUTTON_SLOTS) {
                ItemStack icon = slot == BUTTON ? model(button, title, lore) : hidden("blank");
                view.set(slot, icon, click -> {
                    if (problem.isPresent()) {
                        viewer.playSound(viewer, Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.8f);
                        return;
                    }
                    if (queued) leave(viewer);
                    else join(viewer, mode);
                    menus.refresh(viewer);
                });
            }
        }

        private void cycle(Player viewer, int dir) {
            index += dir;
            viewer.playSound(viewer, Sound.UI_BUTTON_CLICK, 0.5f, 1.4f);
            menus.refresh(viewer);
        }
    }
}
