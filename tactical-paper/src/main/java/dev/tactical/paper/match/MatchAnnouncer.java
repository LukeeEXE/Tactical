package dev.tactical.paper.match;

import dev.tactical.engine.kit.KitSelectionPhase;
import dev.tactical.engine.match.EliminationCause;
import dev.tactical.engine.match.MatchFlowEvent;
import dev.tactical.engine.mode.ModeRules;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.engine.team.Side;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.hud.TeamStyle;
import dev.tactical.paper.message.Messages;
import net.kyori.adventure.text.Component;
import dev.tactical.paper.match.MatchMember;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * System announcements to a match's own participants, in the {@code [icon] message} chat style with players shown as
 * {@code <shield> <head> Name} in their team colour. Texts come from messages/en_US.yml ({@code chat.*} keys) so they
 * can be reworded; announcements are not player chat, so mutes never block them.
 */
final class MatchAnnouncer {

    private final Messages messages;
    private final Logger log;
    private final BooleanSupplier logStates;

    MatchAnnouncer(Messages messages, Logger log, BooleanSupplier logStates) {
        this.messages = messages;
        this.log = log;
        this.logStates = logStates;
    }

    /** Eliminations each player made this round (kill sound streak; an ace for the whole enemy team). */
    private final java.util.Map<java.util.UUID, Integer> roundKills = new java.util.concurrent.ConcurrentHashMap<>();

    void announce(GameMatch match, MatchFlowEvent event) {
        sounds(match, event);
        switch (event) {
            case MatchFlowEvent.StateChanged e -> {
                if (logStates.getAsBoolean()) log.info("[match=" + match.id() + "] " + e.from() + " -> " + e.to()
                        + (e.durationTicks() > 0 ? " (" + e.durationTicks() / ModeRules.TICKS_PER_SECOND + "s)" : ""));
            }
            case MatchFlowEvent.KitSelectionOpened e -> all(match, HudGlyphs.CHAT_PLAYER, "chat.kit-select",
                    "seconds", e.durationTicks() / ModeRules.TICKS_PER_SECOND,
                    "phase", e.phase() == KitSelectionPhase.MATCH_START ? "first half"
                            : e.phase() == KitSelectionPhase.SECOND_HALF ? "second half" : "sudden death");
            case MatchFlowEvent.KitLocked e -> {
                if (e.automatic()) break;
                // only teammates are told: opponents' picks stay hidden until both teams have locked
                Component locked = line(HudGlyphs.CHAT_PLAYER, "chat.kit-locked", "player", ChatStyle.player(match, e.player()),
                        "kit", ChatStyle.kitName(e.kit()));
                for (Player p : match.onlinePlayers()) {
                    if (match.member(p.getUniqueId()).map(MatchMember::team).orElse(null) == e.team()) p.sendMessage(locked);
                }
            }
            case MatchFlowEvent.RoundStarted e -> {
                for (Player p : match.onlinePlayers()) {
                    MatchMember me = match.member(p.getUniqueId()).orElse(null);
                    if (me == null) continue;
                    Side side = e.sides().get(me.team());
                    send(p, HudGlyphs.CHAT_WARNING, e.suddenDeath() ? "chat.round-start-sudden-death" : "chat.round-start",
                            "round", e.round(), "role", Component.text(TeamStyle.roleName(side), TeamStyle.color(me.team())));
                }
            }
            case MatchFlowEvent.RoundLive e -> all(match, HudGlyphs.CHAT_WARNING, "chat.round-live", "round", e.round());
            case MatchFlowEvent.BuyPhaseEnded e -> { }
            case MatchFlowEvent.PlayerEliminated e -> {
                String method = match.takeKillMethod(e.victim()).orElse(
                        e.cause() == EliminationCause.OUT_OF_BOUNDS ? "void" : "generic");
                if (e.cause() == EliminationCause.KILLED && e.killer() != null) {
                    String key = messages.has("chat.kill." + method) ? "chat.kill." + method : "chat.kill";
                    eliminations(match, line(HudGlyphs.CHAT_KILL, key, "victim", ChatStyle.player(match, e.victim()),
                            "killer", ChatStyle.player(match, e.killer())));
                } else {
                    String key = messages.has("chat.died." + method) ? "chat.died." + method : "chat.died";
                    eliminations(match, line(HudGlyphs.CHAT_KILL, key, "victim", ChatStyle.player(match, e.victim()),
                            "cause", e.cause().name().toLowerCase(Locale.ROOT).replace('_', ' ')));
                }
            }
            case MatchFlowEvent.BombPlanted e -> {
                // Only the planting team is told the site; everyone else just hears that it is down.
                TeamId planters = match.member(e.planter()).map(MatchMember::team).orElse(null);
                for (Player p : match.onlinePlayers()) {
                    boolean own = planters != null && match.member(p.getUniqueId()).map(MatchMember::team).orElse(null) == planters;
                    send(p, HudGlyphs.CHAT_WARNING, own ? "chat.bomb-planted" : "chat.bomb-planted-enemy",
                            "player", ChatStyle.player(match, e.planter()), "site", e.site());
                }
            }
            case MatchFlowEvent.BombDefused e -> all(match, HudGlyphs.CHAT_WARNING, "chat.bomb-defused", "player", ChatStyle.player(match, e.defuser()));
            case MatchFlowEvent.BombDetonated e -> all(match, HudGlyphs.CHAT_WARNING, "chat.bomb-exploded");
            case MatchFlowEvent.RoundEnded e -> {
                for (Player p : match.onlinePlayers()) {
                    MatchMember me = match.member(p.getUniqueId()).orElse(null);
                    boolean won = me != null && me.team() == e.winnerTeam();
                    send(p, won ? HudGlyphs.CHAT_CHECK : HudGlyphs.CHAT_WARNING, won ? "chat.round-won" : "chat.round-lost",
                            "team", ChatStyle.team(match, e.winnerTeam()), "round", e.round(),
                            "reason", e.reason().name().toLowerCase(Locale.ROOT).replace('_', ' '),
                            "score_a", Component.text(e.scoreA(), TeamStyle.color(dev.tactical.engine.team.TeamId.A)),
                            "score_b", Component.text(e.scoreB(), TeamStyle.color(dev.tactical.engine.team.TeamId.B)));
                }
            }
            case MatchFlowEvent.HalftimeStarted e -> all(match, HudGlyphs.CHAT_WARNING, "chat.halftime");
            case MatchFlowEvent.SuddenDeathStarted e -> all(match, HudGlyphs.CHAT_WARNING, "chat.sudden-death");
            case MatchFlowEvent.MatchEnded e -> {
                if (e.winner() == null) all(match, HudGlyphs.CHAT_WARNING, "chat.match-aborted",
                        "reason", e.reason().name().toLowerCase(Locale.ROOT) + (e.detail().isEmpty() ? "" : " - " + e.detail()));
                log.info("[match=" + match.id() + "] ended: " + e.reason() + " winner=" + e.winner() + " score " + e.scoreA() + "-" + e.scoreB());
            }
            case MatchFlowEvent.Paused e -> all(match, HudGlyphs.CHAT_WARNING, "chat.paused", "reason", e.reason().isEmpty() ? "" : " (" + e.reason() + ")");
            case MatchFlowEvent.ResumeCountdown e -> all(match, HudGlyphs.CHAT_WARNING, "chat.resume-countdown", "seconds", e.countdownTicks() / ModeRules.TICKS_PER_SECOND);
            case MatchFlowEvent.Resumed e -> all(match, HudGlyphs.CHAT_WARNING, "chat.resumed");
            case MatchFlowEvent.PlayerDisconnected e -> all(match, HudGlyphs.CHAT_WARNING, "chat.disconnected", "player", ChatStyle.player(match, e.player()));
            case MatchFlowEvent.PlayerReconnected e -> all(match, HudGlyphs.CHAT_WARNING, "chat.reconnected", "player", ChatStyle.player(match, e.player()));
            default -> { }
        }
    }

    /** Kill streak sounds, the GO of the countdown, and the round won / lost title and sound. */
    private void sounds(GameMatch match, MatchFlowEvent event) {
        switch (event) {
            case MatchFlowEvent.RoundStarted e -> {
                for (MatchMember m : match.members()) roundKills.remove(m.uuid());
            }
            case MatchFlowEvent.RoundLive e -> {
                net.kyori.adventure.title.Title go = net.kyori.adventure.title.Title.title(
                        Component.text("GO!", NamedTextColor.GREEN).decorate(net.kyori.adventure.text.format.TextDecoration.BOLD),
                        Component.empty(), net.kyori.adventure.title.Title.Times.times(java.time.Duration.ZERO,
                                java.time.Duration.ofMillis(800), java.time.Duration.ofMillis(300)));
                for (Player p : match.onlinePlayers()) {
                    p.showTitle(go);
                    play(p, "countdown_go");
                }
            }
            case MatchFlowEvent.PlayerEliminated e -> {
                if (e.cause() != EliminationCause.KILLED || e.killer() == null) return;
                Player killer = org.bukkit.Bukkit.getPlayer(e.killer());
                int n = roundKills.merge(e.killer(), 1, Integer::sum);
                TeamId killerTeam = match.member(e.killer()).map(MatchMember::team).orElse(null);
                long enemies = match.members().stream().filter(m -> m.team() != killerTeam).count();
                if (killer != null) play(killer, enemies > 1 && n >= enemies ? "ace" : "kill_" + Math.min(4, n));
            }
            case MatchFlowEvent.RoundEnded e -> {
                for (Player p : match.onlinePlayers()) {
                    MatchMember me = match.member(p.getUniqueId()).orElse(null);
                    if (me == null) continue;
                    boolean won = me.team() == e.winnerTeam();
                    p.showTitle(net.kyori.adventure.title.Title.title(
                            Component.text(won ? "Round Won" : "Round Lost", won ? NamedTextColor.GREEN : NamedTextColor.RED)
                                    .decorate(net.kyori.adventure.text.format.TextDecoration.BOLD),
                            Component.text(roundEndReason(e.reason(), won), NamedTextColor.GRAY),
                            net.kyori.adventure.title.Title.Times.times(java.time.Duration.ofMillis(150),
                                    java.time.Duration.ofMillis(2500), java.time.Duration.ofMillis(500))));
                    play(p, won ? "round_victory" : "round_loss");
                }
            }
            default -> { }
        }
    }

    /** "Enemy Defused", "Bomb Detonated", "Team Wiped"... from the viewer's side. */
    private static String roundEndReason(dev.tactical.engine.round.RoundEndReason r, boolean won) {
        return switch (r) {
            case BOMB_DEFUSED -> won ? "Bomb Defused" : "Enemy Defused";
            case BOMB_DETONATED -> "Bomb Detonated";
            case DEFENDERS_ELIMINATED_AFTER_PLANT, ATTACKERS_ELIMINATED, DEFENDERS_ELIMINATED -> won ? "Enemy Team Wiped" : "Team Wiped";
            case TIME_EXPIRED -> "Time Ran Out";
            case FORCED -> "Round Ended";
        };
    }

    private static void play(Player p, String name) {
        p.playSound(net.kyori.adventure.sound.Sound.sound(net.kyori.adventure.key.Key.key("tactical", "game." + name),
                net.kyori.adventure.sound.Sound.Source.MASTER, 1f, 1f));
    }

    private void all(GameMatch match, char icon, String key, Object... placeholders) {
        Component line = line(icon, key, placeholders);
        for (Player p : match.onlinePlayers()) p.sendMessage(line);
    }

    /** Kill/death lines go only to players who chose chat (or both) with /killfeed. */
    private static void eliminations(GameMatch match, Component line) {
        for (Player p : match.onlinePlayers()) if (dev.tactical.paper.hud.KillFeed.wantsChat(p)) p.sendMessage(line);
    }

    private void send(Player p, char icon, String key, Object... placeholders) {
        p.sendMessage(line(icon, key, placeholders));
    }

    /** Icons and brackets take the colour of the message's own text (death messages: grey brackets, art icon). */
    private Component line(char icon, String key, Object... placeholders) {
        Component body = messages.render(key, placeholders);
        if (icon == HudGlyphs.CHAT_KILL) return ChatStyle.line(icon, body); // death messages: art icon, grey brackets
        return ChatStyle.line(icon, messageColor(key), body);
    }

    /**
     * First colour the message template itself gives to visible text (placeholders such as {@code <player>} are left
     * unresolved, so a player's team colour never counts). White if the template has no colour.
     */
    private net.kyori.adventure.text.format.TextColor messageColor(String key) {
        net.kyori.adventure.text.format.TextColor c = firstColor(messages.render(key), null);
        return c == null ? NamedTextColor.WHITE : c;
    }

    private static net.kyori.adventure.text.format.TextColor firstColor(Component c, net.kyori.adventure.text.format.TextColor inherited) {
        net.kyori.adventure.text.format.TextColor color = c.color() != null ? c.color() : inherited;
        if (c instanceof net.kyori.adventure.text.TextComponent t) {
            String visible = t.content().replaceAll("<[^>]*>", "").trim();
            if (!visible.isEmpty() && color != null) return color;
        }
        for (Component child : c.children()) {
            net.kyori.adventure.text.format.TextColor found = firstColor(child, color);
            if (found != null) return found;
        }
        return null;
    }
}
