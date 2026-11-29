package dev.tactical.paper.hud;

import dev.tactical.engine.match.MatchFlow;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.stats.MatchStats;
import dev.tactical.paper.stats.StatsTracker;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.ToIntFunction;

/**
 * The tab list of match players: a scoreboard in the tab list header, two team columns side by side (the viewer's team
 * on the left): the team header (score, name, stat legend, team money), then one row per player (head, or a skull when
 * dead; name, greyed when dead; kills, deaths, assists, money). Opponents' money only updates outside the buy phase. The footer reads
 * {@code <mode>  Round <n>  [W] [L] ... [/] [/]} (the viewer's team's rounds, then the rounds still needed to win). The usual player rows are hidden (unlisted) for match players and come back
 * when they leave the match. Rows are pixel-aligned with negative-space advances, every line padded to one width
 * (the client centres each header line).
 */
public final class TabListService implements Service {

    private static final int COL = 214, GAP = 14;
    private static final int NAME_X = 12, DOTS_END = 118;
    private static final int[] STAT_RIGHT = {136, 158, 180, 204}; // kills, deaths, assists, money: number right edges
    private static final char[] STAT_ICON = {HudGlyphs.STAT_KILLS, HudGlyphs.STAT_DEATHS, HudGlyphs.STAT_ASSISTS, HudGlyphs.CHAT_COIN};

    private final Plugin plugin;
    private final MatchService matches;
    private final StatsTracker stats;
    private final ConfigService config;
    private final ToIntFunction<Player> money;
    /** Players whose tab list we changed (header/footer and unlisted rows). */
    private final Set<UUID> styled = new HashSet<>();
    /**
     * Money as opponents see it: updated whenever it is NOT the buy phase, frozen during it, so nobody can watch what
     * the other team buys live (their own team's money is always live).
     */
    private final Map<dev.tactical.engine.id.MatchId, Map<UUID, Integer>> publicMoney = new java.util.HashMap<>();
    private BukkitTask task;

    public TabListService(Plugin plugin, MatchService matches, StatsTracker stats, ConfigService config, ToIntFunction<Player> money) {
        this.plugin = plugin;
        this.matches = matches;
        this.stats = stats;
        this.config = config;
        this.money = money;
    }

    @Override
    public void enable() {
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 10L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        for (UUID id : styled) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) restore(p);
        }
        styled.clear();
    }

    private void tick() {
        Set<UUID> now = new HashSet<>();
        publicMoney.keySet().removeIf(id -> matches.matches().stream().noneMatch(x -> x.id().equals(id)));
        for (GameMatch m : matches.matches()) {
            Map<UUID, Integer> pub = publicMoney.computeIfAbsent(m.id(), k -> new java.util.HashMap<>());
            if (m.state() != dev.tactical.engine.state.MatchState.BUY_PHASE) {
                for (MatchMember x : m.members()) {
                    Player p = Bukkit.getPlayer(x.uuid());
                    if (p != null) pub.put(x.uuid(), money.applyAsInt(p));
                }
            }
            for (Player viewer : m.onlinePlayers()) {
                now.add(viewer.getUniqueId());
                render(m, viewer);
                for (Player other : Bukkit.getOnlinePlayers()) {
                    try {
                        if (viewer.isListed(other)) viewer.unlistPlayer(other); // the scoreboard replaces the rows
                    } catch (RuntimeException ignored) {
                        // e.g. a player that cannot be unlisted for this viewer: keep its row
                    }
                }
            }
        }
        for (UUID id : new HashSet<>(styled)) {
            if (now.contains(id)) continue;
            Player p = Bukkit.getPlayer(id);
            if (p != null) restore(p);
            styled.remove(id);
        }
        styled.addAll(now);
    }

    private static void restore(Player p) {
        p.sendPlayerListHeaderAndFooter(Component.empty(), Component.empty());
        for (Player other : Bukkit.getOnlinePlayers()) if (!p.isListed(other) && p.canSee(other)) p.listPlayer(other);
    }

    // ------------------------------------------------------------------ rendering

    /** A line being built with its exact width in pixels. */
    private static final class Row {
        final TextComponent.Builder b = Component.text();
        int x;

        Row text(String s, TextColor c) {
            b.append(Component.text(s, c));
            x += HudText.vanillaWidth(s);
            return this;
        }

        Row bold(String s, TextColor c) {
            b.append(Component.text(s, c).decorate(TextDecoration.BOLD));
            x += HudText.vanillaWidth(s) + s.length();
            return this;
        }

        Row icon(char glyph, TextColor tint) {
            Component i = ChatStyle.icon(glyph);
            b.append(tint == null ? i : i.color(tint));
            x += ChatStyle.advance(glyph);
            return this;
        }

        Row component(Component c, int width) {
            b.append(c);
            x += width;
            return this;
        }

        Row to(int target) {
            if (target > x) {
                b.append(TextOffsets.space(target - x));
                x = target;
            }
            return this;
        }

        /** A number whose right edge is at {@code right}, followed by an icon. */
        Row stat(String value, int right, char icon, TextColor color) {
            to(Math.max(x + 2, right - HudText.vanillaWidth(value)));
            text(value, color);
            to(x + 1);
            return icon(icon, null);
        }
    }

    private void render(GameMatch m, Player viewer) {
        MatchMember me = m.member(viewer.getUniqueId()).orElse(null);
        TeamId left = me != null ? me.team() : TeamId.A;
        TeamId right = left.other();
        Map<UUID, MatchStats> st = stats.stats(m.id());
        Map<UUID, Integer> pub = publicMoney.getOrDefault(m.id(), Map.of());
        List<Row> a = column(m, left, st, null); // your own team: live money
        List<Row> b = column(m, right, st, me == null ? null : pub); // opponents: as of the end of the last buy phase
        Component nl = Component.newline();
        TextComponent.Builder header = Component.text();
        header.append(Component.text(" ")).append(nl);
        int lines = Math.max(a.size(), b.size());
        for (int i = 0; i < lines; i++) {
            Row l = i < a.size() ? a.get(i) : new Row();
            Row r = i < b.size() ? b.get(i) : new Row();
            l.to(COL);
            r.to(COL);
            header.append(l.b.build()).append(TextOffsets.space(GAP)).append(r.b.build());
            if (i < lines - 1) header.append(nl);
        }
        header.append(nl).append(Component.text(" "));
        viewer.sendPlayerListHeaderAndFooter(header.build(), footer(m, left));
    }

    private int cash(MatchMember x, Map<UUID, Integer> frozen) {
        if (frozen != null) return frozen.getOrDefault(x.uuid(), -1);
        Player p = Bukkit.getPlayer(x.uuid());
        return p == null ? -1 : money.applyAsInt(p);
    }

    /** {@code frozen}: money to show instead of the live balance (opponents), or null for live money. */
    private List<Row> column(GameMatch m, TeamId team, Map<UUID, MatchStats> st, Map<UUID, Integer> frozen) {
        MatchFlow f = m.flow();
        List<MatchMember> members = new ArrayList<>(m.members().stream().filter(x -> x.team() == team).toList());
        members.sort(Comparator.comparingInt((MatchMember x) -> st.getOrDefault(x.uuid(), new MatchStats()).kills).reversed()
                .thenComparing(MatchMember::name));
        TextColor color = TeamStyle.color(team);
        List<Row> rows = new ArrayList<>();
        // team header: score, shield, side, legend, team money
        int teamMoney = 0;
        for (MatchMember x : members) teamMoney += Math.max(0, cash(x, frozen));
        Row h = new Row();
        h.bold(String.valueOf(f.scoreOf(team)), NamedTextColor.WHITE).text(" ", NamedTextColor.WHITE)
                .icon(HudGlyphs.CHAT_TEAM, color).text(" ", NamedTextColor.WHITE)
                .text(TeamStyle.roleName(f.sideOf(team)), color);
        for (int i = 0; i < 3; i++) h.to(Math.max(h.x + 2, STAT_RIGHT[i] + 1)).icon(STAT_ICON[i], null);
        h.stat("$" + String.format("%,d", teamMoney), STAT_RIGHT[3], HudGlyphs.CHAT_COIN, NamedTextColor.GOLD);
        rows.add(h);
        for (MatchMember x : members) {
            boolean alive = f.participant(x.uuid()).map(Participant::active).orElse(false);
            Player p = Bukkit.getPlayer(x.uuid());
            MatchStats s = st.getOrDefault(x.uuid(), new MatchStats());
            Row r = new Row();
            if (!alive) r.icon(HudGlyphs.CHAT_KILL, NamedTextColor.GRAY);
            else if (x.virtual()) r.text("●", color);
            else r.component(Heads.text(x.uuid(), x.name()), config.hud().headAdvance());
            r.to(NAME_X);
            String name = x.name().length() > 16 ? x.name().substring(0, 16) : x.name();
            r.text(name, alive ? color : NamedTextColor.DARK_GRAY);
            r.text(" ", NamedTextColor.DARK_GRAY);
            int dots = Math.max(0, (DOTS_END - r.x) / 2);
            if (dots > 0) r.text(".".repeat(dots), NamedTextColor.DARK_GRAY);
            TextColor num = alive ? NamedTextColor.WHITE : NamedTextColor.GRAY;
            r.stat(String.valueOf(s.kills), STAT_RIGHT[0], STAT_ICON[0], num);
            r.stat(String.valueOf(s.deaths), STAT_RIGHT[1], STAT_ICON[1], num);
            r.stat(String.valueOf(s.assists), STAT_RIGHT[2], STAT_ICON[2], num);
            int cash = cash(x, frozen);
            if (cash >= 0) r.stat("$" + String.format("%,d", cash), STAT_RIGHT[3], STAT_ICON[3], NamedTextColor.GOLD);
            rows.add(r);
        }
        return rows;
    }

    /**
     * {@code <mode>   Round 7   [shield] [W] [L] [W] | [W]}: the round breakdown from the viewer's team's point of view,
     * as in the end-of-match results.
     */
    private Component footer(GameMatch m, TeamId first) {
        MatchFlow f = m.flow();
        Component mode = MiniMessage.miniMessage().deserialize(m.rules().displayName());
        if (mode.color() == null) mode = mode.color(NamedTextColor.YELLOW);
        String round = f.isSuddenDeathRound() ? "Sudden Death" : "Round " + Math.max(1, f.round());
        // played rounds as [W] / [L], then a [/] for every round still needed before a team can win
        int left = Math.max(0, m.rules().roundsToWin() - Math.max(f.scoreOf(TeamId.A), f.scoreOf(TeamId.B)));
        TextComponent.Builder score = Component.text().append(MatchHud.roundHistory(m, first));
        for (int i = 0; i < left; i++) {
            score.append(Component.text(" ")).append(Component.text("[/]", NamedTextColor.GRAY)
                    .font(net.kyori.adventure.key.Key.key("tactical", "pinch")));
        }
        return Component.text()
                .append(Component.newline())
                .append(mode)
                .append(Component.text("   " + round + "   ", NamedTextColor.WHITE))
                .append(score.build())
                .append(Component.newline())
                .build();
    }

    static String plain(Component c) {
        return PlainTextComponentSerializer.plainText().serialize(c);
    }
}
