package dev.tactical.paper.social;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.player.PlayerService;
import dev.tactical.paper.storage.Database;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code /ignore <player>}, {@code /unignore <player>}, {@code /ignore list}. Ignoring someone hides their chat
 * messages (lobby, team and all chat, private messages), blocks their party (and later friend) invites, and mutes them
 * in voice chat for you. They are not told. Stored in {@code player_ignores}; loaded on join, read from any thread.
 */
public final class IgnoreService implements Service, Listener {

    public static final int MAX_IGNORED = 200;
    private static final Set<String> PRIVATE_MESSAGE_COMMANDS = Set.of("msg", "tell", "w", "whisper", "minecraft:msg",
            "minecraft:tell", "minecraft:w");

    private final Plugin plugin;
    private final Database db;
    private final PlayerService players;
    /** player -> ignored player -> name when ignored (online players only). */
    private final Map<UUID, Map<UUID, String>> ignored = new ConcurrentHashMap<>();

    public IgnoreService(Plugin plugin, Database db, PlayerService players) {
        this.plugin = plugin;
        this.db = db;
        this.players = players;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (Player p : Bukkit.getOnlinePlayers()) load(p.getUniqueId());
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
    }

    /** Whether {@code viewer} ignores {@code other}. Thread-safe. */
    public boolean ignores(UUID viewer, UUID other) {
        Map<UUID, String> m = ignored.get(viewer);
        return m != null && m.containsKey(other);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        load(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        ignored.remove(e.getPlayer().getUniqueId());
    }

    private void load(UUID id) {
        db.async(c -> {
            Map<UUID, String> out = new ConcurrentHashMap<>();
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT i.ignored_uuid, COALESCE(p.last_name, i.ignored_uuid) FROM player_ignores i
                    LEFT JOIN players p ON p.uuid = i.ignored_uuid WHERE i.uuid = ? ORDER BY i.created_at""")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.put(UUID.fromString(rs.getString(1)), rs.getString(2));
                }
            }
            return out;
        }).thenAccept(m -> {
            if (Bukkit.getPlayer(id) != null) ignored.put(id, m);
        });
    }

    // ------------------------------------------------------------------ private messages

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        String[] parts = e.getMessage().substring(1).split(" ", 3);
        if (parts.length < 3 || !PRIVATE_MESSAGE_COMMANDS.contains(parts[0].toLowerCase(Locale.ROOT))) return;
        Player target = Bukkit.getPlayerExact(parts[1]);
        if (target != null && ignores(target.getUniqueId(), e.getPlayer().getUniqueId())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(Component.text("You cannot message " + target.getName() + ".", NamedTextColor.RED));
        }
    }

    // ------------------------------------------------------------------ commands

    private CompletableFuture<Optional<UUID>> resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(Optional.of(online.getUniqueId()));
        return players.findByName(name);
    }

    private void ignore(Player p, String name) {
        resolve(name).thenAcceptAsync(found -> {
            if (!p.isOnline()) return;
            if (found.isEmpty()) {
                p.sendMessage(Component.text("No player called '" + name + "' has played here.", NamedTextColor.RED));
                return;
            }
            ignore(p, found.get(), name);
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }


    /** Ignores {@code target} for {@code p} (main thread), with feedback. */
    public void ignore(Player p, UUID target, String name) {
        if (target.equals(p.getUniqueId())) {
            p.sendMessage(Component.text("You cannot ignore yourself.", NamedTextColor.RED));
            return;
        }
        Map<UUID, String> mine = ignored.computeIfAbsent(p.getUniqueId(), k -> new ConcurrentHashMap<>());
        if (mine.containsKey(target)) {
            p.sendMessage(Component.text("You already ignore " + mine.get(target) + ". ", NamedTextColor.GRAY)
                    .append(Component.text("/unignore " + mine.get(target), NamedTextColor.WHITE))
                    .append(Component.text(" to stop.", NamedTextColor.GRAY)));
            return;
        }
        if (mine.size() >= MAX_IGNORED) {
            p.sendMessage(Component.text("You can ignore at most " + MAX_IGNORED + " players.", NamedTextColor.RED));
            return;
        }
        Player t = Bukkit.getPlayer(target);
        String shown = t != null ? t.getName() : name;
        mine.put(target, shown);
        db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT OR IGNORE INTO player_ignores (uuid, ignored_uuid, created_at) VALUES (?, ?, ?)")) {
                ps.setString(1, p.getUniqueId().toString());
                ps.setString(2, target.toString());
                ps.setLong(3, System.currentTimeMillis());
                return ps.executeUpdate();
            }
        });
        p.sendMessage(Component.text("You now ignore " + shown + ": you will not see their messages, get their invites "
                + "or hear them in voice chat. ", NamedTextColor.GRAY)
                .append(Component.text("/unignore " + shown, NamedTextColor.WHITE))
                .append(Component.text(" to undo.", NamedTextColor.GRAY)));
    }

    private void unignore(Player p, String name) {
        Map<UUID, String> mine = ignored.getOrDefault(p.getUniqueId(), Map.of());
        UUID target = null;
        for (Map.Entry<UUID, String> e : mine.entrySet()) {
            if (e.getValue().equalsIgnoreCase(name)) target = e.getKey();
        }
        Player online = Bukkit.getPlayerExact(name);
        if (target == null && online != null && mine.containsKey(online.getUniqueId())) target = online.getUniqueId();
        if (target == null) {
            p.sendMessage(Component.text("You do not ignore '" + name + "'.", NamedTextColor.RED));
            return;
        }
        String shown = mine.remove(target);
        UUID t = target;
        db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM player_ignores WHERE uuid = ? AND ignored_uuid = ?")) {
                ps.setString(1, p.getUniqueId().toString());
                ps.setString(2, t.toString());
                return ps.executeUpdate();
            }
        });
        p.sendMessage(Component.text("You no longer ignore " + shown + ".", NamedTextColor.GRAY));
    }

    private void list(Player p) {
        Map<UUID, String> mine = ignored.getOrDefault(p.getUniqueId(), Map.of());
        if (mine.isEmpty()) {
            p.sendMessage(Component.text("You do not ignore anyone.", NamedTextColor.GRAY));
            return;
        }
        p.sendMessage(Component.text("Ignored (" + mine.size() + "): ", NamedTextColor.GRAY)
                .append(Component.text(String.join(", ", new LinkedHashMap<>(mine).values()), NamedTextColor.WHITE)));
    }

    public List<LiteralCommandNode<CommandSourceStack>> commands() {
        LiteralCommandNode<CommandSourceStack> ignore = Commands.literal("ignore")
                .requires(src -> src.getExecutor() instanceof Player)
                .executes(ctx -> {
                    list((Player) ctx.getSource().getExecutor());
                    return 1;
                })
                .then(Commands.literal("list").executes(ctx -> {
                    list((Player) ctx.getSource().getExecutor());
                    return 1;
                }))
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            Player self = ctx.getSource().getExecutor() instanceof Player pl ? pl : null;
                            for (Player o : Bukkit.getOnlinePlayers()) {
                                if (o == self || (self != null && ignores(self.getUniqueId(), o.getUniqueId()))) continue;
                                if (o.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
                            }
                            return b.buildFuture();
                        })
                        .executes(ctx -> {
                            ignore((Player) ctx.getSource().getExecutor(), StringArgumentType.getString(ctx, "player"));
                            return 1;
                        }))
                .build();
        LiteralCommandNode<CommandSourceStack> unignore = Commands.literal("unignore")
                .requires(src -> src.getExecutor() instanceof Player)
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            if (ctx.getSource().getExecutor() instanceof Player self) {
                                for (String n : ignored.getOrDefault(self.getUniqueId(), Map.of()).values()) {
                                    if (n.toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(n);
                                }
                            }
                            return b.buildFuture();
                        })
                        .executes(ctx -> {
                            unignore((Player) ctx.getSource().getExecutor(), StringArgumentType.getString(ctx, "player"));
                            return 1;
                        }))
                .build();
        return List.of(ignore, unignore);
    }
}
