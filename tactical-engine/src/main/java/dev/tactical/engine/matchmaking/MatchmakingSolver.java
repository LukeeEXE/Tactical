package dev.tactical.engine.matchmaking;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Forms one full match (two teams of exactly {@code teamSize}) out of a queue of groups.
 * <ul>
 *   <li>Groups (parties) are never split, and a group larger than a team never gets a match.</li>
 *   <li>The group waiting longest is always in the match (nobody is skipped forever). The other groups are taken from
 *       the queue so that everyone's rating is close: a rating window around the oldest group's average starts at
 *       {@link Settings#baseWindow} and widens with that group's waiting time; beyond {@link Settings#openAfterMillis}
 *       anyone fits.</li>
 *   <li>Among the possible choices, the one whose best team split has the smallest difference in average rating wins
 *       (ties: the one whose groups waited longest). The split itself keeps every group on one team.</li>
 * </ul>
 * Pure and deterministic; the search is bounded ({@link Settings#maxCandidates} groups considered).
 */
public final class MatchmakingSolver {

    /**
     * @param baseWindow        rating window (± around the oldest group's average) right after queueing
     * @param windowPerSecond   how much the window widens per second the oldest group has waited
     * @param openAfterMillis   after this long, any rating fits
     * @param maxCandidates     how many groups (oldest first) the search looks at
     */
    public record Settings(double baseWindow, double windowPerSecond, long openAfterMillis, int maxCandidates) {
        public static final Settings DEFAULT = new Settings(150, 10, 90_000, 24);
    }

    /** A formed match: the groups on each team (each team has exactly {@code teamSize} players). */
    public record Result(List<QueueGroup> teamA, List<QueueGroup> teamB, double averageA, double averageB) {
        public double difference() {
            return Math.abs(averageA - averageB);
        }
    }

    private MatchmakingSolver() {
    }

    public static Optional<Result> solve(List<QueueGroup> queue, int teamSize, long now) {
        return solve(queue, teamSize, now, Settings.DEFAULT);
    }

    public static Optional<Result> solve(List<QueueGroup> queue, int teamSize, long now, Settings settings) {
        if (teamSize < 1) throw new IllegalArgumentException("teamSize must be at least 1");
        List<QueueGroup> waiting = new ArrayList<>();
        for (QueueGroup g : queue) if (g.size() <= teamSize) waiting.add(g);
        waiting.sort(Comparator.comparingLong(QueueGroup::queuedAt).thenComparing(g -> g.id().toString()));
        // the oldest group that can be part of a match at all anchors it
        for (int anchor = 0; anchor < waiting.size(); anchor++) {
            Optional<Result> r = solveAround(waiting, anchor, teamSize, now, settings);
            if (r.isPresent()) return r;
        }
        return Optional.empty();
    }

    private static Optional<Result> solveAround(List<QueueGroup> waiting, int anchorIndex, int teamSize, long now, Settings s) {
        QueueGroup anchor = waiting.get(anchorIndex);
        long waited = Math.max(0, now - anchor.queuedAt());
        double window = waited >= s.openAfterMillis() ? Double.POSITIVE_INFINITY
                : s.baseWindow() + s.windowPerSecond() * (waited / 1000.0);
        double centre = anchor.averageMmr();
        List<QueueGroup> pool = new ArrayList<>();
        for (int i = anchorIndex + 1; i < waiting.size() && pool.size() < s.maxCandidates(); i++) {
            QueueGroup g = waiting.get(i);
            if (fits(g, centre, window)) pool.add(g);
        }
        int needed = teamSize * 2 - anchor.size();
        Search search = new Search(anchor, pool, teamSize, needed);
        search.run(0, new ArrayList<>(), 0);
        return Optional.ofNullable(search.best);
    }

    private static boolean fits(QueueGroup g, double centre, double window) {
        if (Double.isInfinite(window)) return true;
        for (double m : g.mmr()) if (Math.abs(m - centre) > window) return false;
        return true;
    }

    /** Depth-first search over subsets of the pool that fill the match exactly; keeps the best split. */
    private static final class Search {
        private static final int NODE_LIMIT = 100_000;
        /** Complete choices whose split is evaluated (each costs up to 2^groups). */
        private static final int LEAF_LIMIT = 3_000;
        private int leaves;
        private final QueueGroup anchor;
        private final List<QueueGroup> pool;
        private final int teamSize;
        private final int needed;
        private int nodes;
        Result best;
        long bestWait = Long.MAX_VALUE;

        Search(QueueGroup anchor, List<QueueGroup> pool, int teamSize, int needed) {
            this.anchor = anchor;
            this.pool = pool;
            this.teamSize = teamSize;
            this.needed = needed;
        }

        void run(int from, List<QueueGroup> chosen, int count) {
            if (++nodes > NODE_LIMIT || leaves >= LEAF_LIMIT) return;
            if (count == needed) {
                leaves++;
                consider(chosen);
                return;
            }
            for (int i = from; i < pool.size(); i++) {
                QueueGroup g = pool.get(i);
                if (count + g.size() > needed) continue;
                chosen.add(g);
                run(i + 1, chosen, count + g.size());
                chosen.removeLast();
                if (best != null && best.difference() == 0) return;
            }
        }

        private void consider(List<QueueGroup> chosen) {
            List<QueueGroup> all = new ArrayList<>(chosen.size() + 1);
            all.add(anchor);
            all.addAll(chosen);
            Result split = bestSplit(all, teamSize);
            if (split == null) return;
            long wait = 0; // sum of queue times: smaller = older groups
            for (QueueGroup g : chosen) wait += g.queuedAt();
            boolean better = best == null || split.difference() < best.difference() - 1e-9
                    || (Math.abs(split.difference() - best.difference()) <= 1e-9 && wait < bestWait);
            if (better) {
                best = split;
                bestWait = wait;
            }
        }
    }

    /**
     * The split of {@code groups} (exactly {@code 2 * teamSize} players) into two full teams, keeping groups whole, with
     * the smallest difference in average rating; null if none exists. The first group is always on team A.
     */
    static Result bestSplit(List<QueueGroup> groups, int teamSize) {
        int n = groups.size();
        if (n > 30) throw new IllegalArgumentException("too many groups");
        double total = 0;
        for (QueueGroup g : groups) total += g.totalMmr();
        Result best = null;
        // the first group fixed on team A: every split is seen once
        for (int mask = 0; mask < (1 << (n - 1)); mask++) {
            int sizeA = groups.getFirst().size();
            double sumA = groups.getFirst().totalMmr();
            for (int i = 1; i < n; i++) {
                if ((mask & (1 << (i - 1))) != 0) {
                    sizeA += groups.get(i).size();
                    sumA += groups.get(i).totalMmr();
                }
            }
            if (sizeA != teamSize) continue;
            double avgA = sumA / teamSize;
            double avgB = (total - sumA) / teamSize;
            if (best == null || Math.abs(avgA - avgB) < best.difference() - 1e-9) {
                List<QueueGroup> a = new ArrayList<>();
                List<QueueGroup> b = new ArrayList<>();
                a.add(groups.getFirst());
                for (int i = 1; i < n; i++) ((mask & (1 << (i - 1))) != 0 ? a : b).add(groups.get(i));
                best = new Result(List.copyOf(a), List.copyOf(b), avgA, avgB);
            }
        }
        return best;
    }
}
