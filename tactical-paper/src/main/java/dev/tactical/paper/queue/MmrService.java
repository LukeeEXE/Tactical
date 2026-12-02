package dev.tactical.paper.queue;

import dev.tactical.engine.match.MatchEndReason;
import dev.tactical.engine.match.MatchFlowEvent;
import dev.tactical.engine.matchmaking.MmrRules;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchLifecycleHook;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.stats.MatchStats;
import dev.tactical.paper.stats.StatsTracker;
import dev.tactical.paper.storage.Database;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Hidden matchmaking rating per player and mode ({@link MmrRules}), stored in {@code player_mmr}. Loaded when a player
 * joins (the queue uses the cached value; {@link MmrRules#START} until loaded or for new players) and updated after
 * every rated match: real (not test) matches that were played to the end or forfeited. Nobody is ever shown a rating.
 */
public final class MmrService implements Service, Listener, MatchLifecycleHook {

    public record Rating(double mmr, int matches) {
        static final Rating NEW = new Rating(MmrRules.START, 0);
    }

    private final Plugin plugin;
    private final Database db;
    private final MatchService matches;
    private final StatsTracker stats;
    private final Logger log;
    /** uuid -> mode -> rating, for online players. */
    private final Map<UUID, Map<String, Rating>> cache = new ConcurrentHashMap<>();

    public MmrService(Plugin plugin, Database db, MatchService matches, StatsTracker stats, Logger log) {
        this.plugin = plugin;
        this.db = db;
        this.matches = matches;
        this.stats = stats;
        this.log = log;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        matches.addHook(this);
        for (var p : Bukkit.getOnlinePlayers()) load(p.getUniqueId());
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
    }

    public double mmr(UUID player, String mode) {
        return rating(player, mode).mmr();
    }

    public Rating rating(UUID player, String mode) {
        return cache.getOrDefault(player, Map.of()).getOrDefault(mode, Rating.NEW);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        load(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        // keep it while they are still in a match (they may come back); dropped on the next quit otherwise
        if (matches.matchOf(id).isEmpty()) cache.remove(id);
    }

    private void load(UUID id) {
        db.async(c -> read(c, id)).thenAccept(r -> {
            if (Bukkit.getPlayer(id) != null || matches.matchOf(id).isPresent()) cache.put(id, r);
        });
    }

    private static Map<String, Rating> read(Connection c, UUID id) throws SQLException {
        Map<String, Rating> out = new ConcurrentHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT mode, mmr, matches FROM player_mmr WHERE uuid = ?")) {
            ps.setString(1, id.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getString(1), new Rating(rs.getDouble(2), rs.getInt(3)));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ updates after a match

    @Override
    public CompletableFuture<Void> prepare(GameMatch match, MatchService.MatchRequest request) {
        if (!match.isTest()) match.bus().subscribe(MatchFlowEvent.MatchEnded.class, e -> onEnded(match, e));
        return CompletableFuture.completedFuture(null);
    }

    private record Played(UUID uuid, TeamId team, double performance) {
    }

    private void onEnded(GameMatch match, MatchFlowEvent.MatchEnded end) {
        if (end.winner() == null) return;
        if (end.reason() != MatchEndReason.COMPLETED && end.reason() != MatchEndReason.FORFEIT) return;
        String mode = match.rules().id();
        // performance: score relative to the team's average score
        Map<UUID, MatchStats> s = stats.stats(match.id());
        Map<TeamId, Double> teamScore = new HashMap<>();
        Map<TeamId, Integer> teamCount = new HashMap<>();
        for (MatchMember mm : match.members()) {
            if (mm.virtual()) continue;
            MatchStats st = s.get(mm.uuid());
            teamScore.merge(mm.team(), st == null ? 0 : st.score(), Double::sum);
            teamCount.merge(mm.team(), 1, Integer::sum);
        }
        List<Played> played = new ArrayList<>();
        for (MatchMember mm : match.members()) {
            if (mm.virtual()) continue;
            MatchStats st = s.get(mm.uuid());
            double avg = teamScore.getOrDefault(mm.team(), 0.0) / Math.max(1, teamCount.getOrDefault(mm.team(), 1));
            double perf = avg <= 0 ? 1 : (st == null ? 0 : st.score()) / avg;
            played.add(new Played(mm.uuid(), mm.team(), perf));
        }
        if (played.isEmpty()) return;
        TeamId winner = end.winner();
        long now = System.currentTimeMillis();
        db.transaction(c -> {
            Map<UUID, Rating> before = new HashMap<>();
            for (Played p : played) before.put(p.uuid(), read(c, p.uuid()).getOrDefault(mode, Rating.NEW));
            Map<TeamId, Double> sum = new HashMap<>();
            Map<TeamId, Integer> n = new HashMap<>();
            for (Played p : played) {
                sum.merge(p.team(), before.get(p.uuid()).mmr(), Double::sum);
                n.merge(p.team(), 1, Integer::sum);
            }
            Map<UUID, Rating> after = new HashMap<>();
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO player_mmr (uuid, mode, mmr, matches, wins, updated_at) VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (uuid, mode) DO UPDATE SET mmr = excluded.mmr, matches = excluded.matches,
                        wins = player_mmr.wins + excluded.wins, updated_at = excluded.updated_at""")) {
                for (Played p : played) {
                    TeamId other = p.team() == TeamId.A ? TeamId.B : TeamId.A;
                    double own = sum.get(p.team()) / n.get(p.team());
                    double opp = n.containsKey(other) ? sum.get(other) / n.get(other) : own;
                    Rating r = before.get(p.uuid());
                    boolean won = p.team() == winner;
                    double next = MmrRules.apply(r.mmr(), MmrRules.change(own, opp, won, r.matches(), p.performance()));
                    Rating nr = new Rating(next, r.matches() + 1);
                    after.put(p.uuid(), nr);
                    ps.setString(1, p.uuid().toString());
                    ps.setString(2, mode);
                    ps.setDouble(3, next);
                    ps.setInt(4, nr.matches());
                    ps.setInt(5, won ? 1 : 0);
                    ps.setLong(6, now);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return after;
        }).whenComplete((after, t) -> {
            if (t != null) {
                log.log(Level.WARNING, "[mmr] could not update ratings for " + match.id(), t);
                return;
            }
            after.forEach((id, r) -> {
                Map<String, Rating> m = cache.get(id);
                if (m != null) m.put(mode, r);
            });
        });
    }
}
