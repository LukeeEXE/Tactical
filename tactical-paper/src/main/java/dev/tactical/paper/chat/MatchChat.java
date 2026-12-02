package dev.tactical.paper.chat;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.paper.hud.TeamStyle;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Chat inside a match: what a player types goes to their own team ("[Team]"); starting the message with {@code !}
 * (or using {@code /all <message>}) sends it to everyone in the match ("[All]"). Players outside matches chat as
 * usual and never see match chat. The console always sees everything.
 */
public final class MatchChat implements Listener {

    private final MatchService matches;

    public MatchChat(MatchService matches) {
        this.matches = matches;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        Player sender = e.getPlayer();
        GameMatch m = matches.matchOf(sender.getUniqueId()).orElse(null);
        MatchMember me = m == null ? null : m.member(sender.getUniqueId()).orElse(null);
        if (me == null) {
            // lobby chat: players in a match do not get it
            e.viewers().removeIf(a -> a instanceof Player p && matches.matchOf(p.getUniqueId()).isPresent());
            return;
        }
        String plain = PlainTextComponentSerializer.plainText().serialize(e.message());
        boolean all = plain.startsWith("!") && plain.length() > 1;
        Component message = all ? Component.text(plain.substring(1).trim()) : e.message();
        e.viewers().clear();
        e.viewers().add(Bukkit.getConsoleSender());
        for (Player p : m.onlinePlayers()) {
            MatchMember other = m.member(p.getUniqueId()).orElse(null);
            if (all || (other != null && other.team() == me.team())) e.viewers().add(p);
        }
        Component line = format(me, sender.getName(), message, all);
        e.renderer(ChatRenderer.viewerUnaware((source, name, msg) -> line));
    }

    /** {@code /all <message>}: to everyone in your match. */
    public LiteralCommandNode<CommandSourceStack> allCommand() {
        return Commands.literal("all")
                .requires(src -> src.getExecutor() instanceof Player)
                .then(Commands.argument("message", StringArgumentType.greedyString()).executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
                    MatchMember me = m == null ? null : m.member(p.getUniqueId()).orElse(null);
                    if (me == null) {
                        p.sendMessage(Component.text("You are not in a match.", NamedTextColor.RED));
                        return 0;
                    }
                    Component line = format(me, p.getName(), Component.text(StringArgumentType.getString(ctx, "message")), true);
                    for (Player t : m.onlinePlayers()) t.sendMessage(line);
                    Bukkit.getConsoleSender().sendMessage(line);
                    return 1;
                }))
                .build();
    }

    private static Component format(MatchMember me, String name, Component message, boolean all) {
        var color = TeamStyle.color(me.team());
        return Component.text()
                .append(all ? Component.text("[All] ", NamedTextColor.GRAY) : Component.text("[Team] ", color))
                .append(Component.text(name, color))
                .append(Component.text(": ", NamedTextColor.GRAY))
                .append(message.colorIfAbsent(NamedTextColor.WHITE))
                .build();
    }
}
