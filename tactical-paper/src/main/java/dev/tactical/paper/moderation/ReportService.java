package dev.tactical.paper.moderation;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.audit.AuditService;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.player.PlayerService;
import dev.tactical.paper.storage.Database;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code /report <player> <reason> [details]} (reasons from moderation.yml: cheating, afk, toxicity...): stored with
 * the match the reported player is in, online staff ({@code tactical.moderation}) are told at once, staff joining later
 * see how many are open. One report per reported player per {@code cooldown-seconds}; nobody can report themselves.
 * Staff: {@code /reports} (open ones), {@code /reports view <id>}, {@code /reports close <id> [note]}.
 */
public final class ReportService implements Service, Listener {

    private final Plugin plugin;
    private final Database db;
    private final PlayerService players;
    private final MatchService matches;
    private final ModerationService moderation;
    private final AuditService audit;
    /** reporter -> reported -> time of the last report. */
    private final Map<UUID, Map<UUID, Long>> lastReport = new ConcurrentHashMap<>();

    public ReportService(Plugin plugin, Database db, PlayerService players, MatchService matches, ModerationService moderation, AuditService audit) {
        this.plugin = plugin;
        this.db = db;
        this.players = players;
        this.matches = matches;
        this.moderation = moderation;
        this.audit = audit;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
    }

    private List<String> reasons() {
        List<String> r = moderation.settings().getStringList("reports.reasons");
        return r.isEmpty() ? List.of("cheating", "afk", "toxicity", "griefing", "harassment", "inappropriate_name", "other") : r;
    }

    private static void fail(CommandSender s, String text) {
        s.sendMessage(ChatStyle.line(HudGlyphs.CHAT_WARNING_RED, NamedTextColor.RED, Component.text(text, NamedTextColor.RED)));
    }

    private static String pretty(String reason) {
        String r = reason.replace('_', ' ');
        return Character.toUpperCase(r.charAt(0)) + r.substring(1);
    }

    private void report(Player p, String targetName, String reasonArg, String details) {
        String reason = reasonArg.toLowerCase(Locale.ROOT);
        if (!reasons().contains(reason)) {
            fail(p, "Unknown reason. Use one of: " + String.join(", ", reasons()));
            return;
        }
        Player online = Bukkit.getPlayerExact(targetName);
        CompletableFuture<Optional<UUID>> who = online != null ? CompletableFuture.completedFuture(Optional.of(online.getUniqueId()))
                : players.findByName(targetName);
        who.thenAcceptAsync(found -> {
            if (found.isEmpty()) {
                fail(p, "No player called '" + targetName + "' has played here.");
                return;
            }
            UUID target = found.get();
            if (target.equals(p.getUniqueId())) {
                fail(p, "You cannot report yourself.");
                return;
            }
            long now = System.currentTimeMillis();
            long cooldown = Math.max(0, moderation.settings().getInt("reports.cooldown-seconds", 120)) * 1000L;
            Long last = lastReport.computeIfAbsent(p.getUniqueId(), k -> new ConcurrentHashMap<>()).get(target);
            if (last != null && now - last < cooldown) {
                fail(p, "You already reported this player. Try again in " + ((cooldown - (now - last)) / 1000 + 1) + "s.");
                return;
            }
            lastReport.get(p.getUniqueId()).put(target, now);
            Player t = Bukkit.getPlayer(target);
            String name = t != null ? t.getName() : targetName;
            String matchId = matches.matchOf(target).map(m -> m.id().value()).orElse(null);
            db.async(c -> {
                try (PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO reports (reporter_uuid, reporter_name, target_uuid, target_name, reason, details, match_id, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, p.getUniqueId().toString());
                    ps.setString(2, p.getName());
                    ps.setString(3, target.toString());
                    ps.setString(4, name);
                    ps.setString(5, reason);
                    ps.setString(6, details);
                    ps.setString(7, matchId);
                    ps.setLong(8, now);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        return keys.next() ? keys.getLong(1) : -1L;
                    }
                }
            }).thenAcceptAsync(id -> {
                p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN, Component.text(
                        "Thanks, your report on " + name + " (" + pretty(reason) + ") was sent to the staff.", NamedTextColor.GREEN)));
                Component notice = Component.text()
                        .append(Component.text("Report #" + id + ": ", NamedTextColor.GOLD))
                        .append(Component.text(p.getName() + " reported " + name + " for " + pretty(reason)
                                + (matchId != null ? " (in " + matchId + ")" : "") + (details != null ? ": " + details : ""), NamedTextColor.YELLOW))
                        .append(Component.text(" [view]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/reports view " + id))
                                .hoverEvent(HoverEvent.showText(Component.text("Show report #" + id))))
                        .build();
                moderation.staffNotice(notice);
            }, r -> Bukkit.getScheduler().runTask(plugin, r));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (!p.hasPermission(ModerationService.PERMISSION)) return;
        db.async(c -> {
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM reports WHERE status = 'OPEN'")) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }).thenAcceptAsync(n -> {
            if (n > 0 && p.isOnline()) p.sendMessage(Component.text("[Mod] ", NamedTextColor.DARK_RED)
                    .append(Component.text(n + " open report" + (n == 1 ? "" : "s") + ". ", NamedTextColor.GOLD))
                    .append(Component.text("/reports", NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/reports"))));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private void list(CommandSender s) {
        db.async(c -> {
            List<Component> out = new ArrayList<>();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                    "SELECT id, reporter_name, target_name, reason, created_at FROM reports WHERE status = 'OPEN' ORDER BY created_at DESC LIMIT 20")) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    out.add(Component.text("#" + id + " ", NamedTextColor.GOLD)
                            .append(Component.text(rs.getString(3) + " - " + pretty(rs.getString(4)) + " (by " + rs.getString(2) + ", "
                                    + new java.text.SimpleDateFormat("MM-dd HH:mm").format(new java.util.Date(rs.getLong(5))) + ")", NamedTextColor.GRAY))
                            .clickEvent(ClickEvent.runCommand("/reports view " + id)));
                }
            }
            return out;
        }).thenAcceptAsync(lines -> {
            s.sendMessage(Component.text("== Open reports (" + lines.size() + (lines.size() == 20 ? "+" : "") + ") ==", NamedTextColor.GOLD));
            if (lines.isEmpty()) s.sendMessage(Component.text("None.", NamedTextColor.GRAY));
            lines.forEach(s::sendMessage);
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private void view(CommandSender s, int id) {
        db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT reporter_name, target_name, reason, details, match_id, created_at, status, handled_by, note
                    FROM reports WHERE id = ?""")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    List<String> l = new ArrayList<>();
                    l.add("Reported: " + rs.getString(2));
                    l.add("By: " + rs.getString(1));
                    l.add("Reason: " + pretty(rs.getString(3)) + (rs.getString(4) != null ? " - " + rs.getString(4) : ""));
                    if (rs.getString(5) != null) l.add("Match: " + rs.getString(5) + " (/game logs to look at the recording)");
                    l.add("When: " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date(rs.getLong(6))));
                    l.add("Status: " + rs.getString(7) + (rs.getString(8) != null ? " by " + rs.getString(8) : "")
                            + (rs.getString(9) != null ? " - " + rs.getString(9) : ""));
                    return l;
                }
            }
        }).thenAcceptAsync(lines -> {
            if (lines == null) {
                fail(s, "No report #" + id + ".");
                return;
            }
            s.sendMessage(Component.text("== Report #" + id + " ==", NamedTextColor.GOLD));
            for (String l : lines) s.sendMessage(Component.text(l, NamedTextColor.GRAY));
            s.sendMessage(Component.text("[close]", NamedTextColor.AQUA).clickEvent(ClickEvent.suggestCommand("/reports close " + id + " ")));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private void close(CommandSender s, int id, String note) {
        db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE reports SET status = 'CLOSED', handled_by = ?, handled_at = ?, note = ? WHERE id = ? AND status = 'OPEN'")) {
                ps.setString(1, s.getName());
                ps.setLong(2, System.currentTimeMillis());
                ps.setString(3, note);
                ps.setInt(4, id);
                return ps.executeUpdate();
            }
        }).thenAcceptAsync(n -> {
            if (n == 0) fail(s, "Report #" + id + " is not open.");
            else {
                s.sendMessage(Component.text("Report #" + id + " closed.", NamedTextColor.GREEN));
                audit.record(s, "REPORT_CLOSE", String.valueOf(id), note == null ? "" : note);
            }
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    public List<LiteralCommandNode<CommandSourceStack>> commands() {
        LiteralCommandNode<CommandSourceStack> report = Commands.literal("report")
                .requires(src -> src.getExecutor() instanceof Player)
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            for (Player o : Bukkit.getOnlinePlayers()) {
                                if (o != ctx.getSource().getExecutor() && o.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
                            }
                            return b.buildFuture();
                        })
                        .then(Commands.argument("reason", StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    for (String r : reasons()) if (r.startsWith(b.getRemainingLowerCase())) b.suggest(r);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> {
                                    report((Player) ctx.getSource().getExecutor(), StringArgumentType.getString(ctx, "player"),
                                            StringArgumentType.getString(ctx, "reason"), null);
                                    return 1;
                                })
                                .then(Commands.argument("details", StringArgumentType.greedyString()).executes(ctx -> {
                                    String d = StringArgumentType.getString(ctx, "details");
                                    report((Player) ctx.getSource().getExecutor(), StringArgumentType.getString(ctx, "player"),
                                            StringArgumentType.getString(ctx, "reason"), d.length() > 200 ? d.substring(0, 200) : d);
                                    return 1;
                                }))))
                .build();
        LiteralCommandNode<CommandSourceStack> reports = Commands.literal("reports")
                .requires(src -> src.getSender().hasPermission(ModerationService.PERMISSION))
                .executes(ctx -> {
                    list(ctx.getSource().getSender());
                    return 1;
                })
                .then(Commands.literal("view").then(Commands.argument("id", IntegerArgumentType.integer(1)).executes(ctx -> {
                    view(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "id"));
                    return 1;
                })))
                .then(Commands.literal("close").then(Commands.argument("id", IntegerArgumentType.integer(1))
                        .executes(ctx -> {
                            close(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "id"), null);
                            return 1;
                        })
                        .then(Commands.argument("note", StringArgumentType.greedyString()).executes(ctx -> {
                            close(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "id"), StringArgumentType.getString(ctx, "note"));
                            return 1;
                        }))))
                .build();
        return List.of(report, reports);
    }
}
