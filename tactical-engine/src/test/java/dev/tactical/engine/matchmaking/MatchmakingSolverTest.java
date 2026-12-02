package dev.tactical.engine.matchmaking;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MatchmakingSolverTest {

    private static long ids;

    static QueueGroup group(long queuedAt, double... mmr) {
        List<UUID> players = new ArrayList<>();
        List<Double> ratings = new ArrayList<>();
        for (double m : mmr) {
            players.add(new UUID(7, ++ids));
            ratings.add(m);
        }
        return new QueueGroup(new UUID(9, ++ids), players, ratings, queuedAt);
    }

    static int players(List<QueueGroup> groups) {
        return groups.stream().mapToInt(QueueGroup::size).sum();
    }

    @Test
    void waitsForAFullMatch() {
        List<QueueGroup> q = new ArrayList<>();
        for (int i = 0; i < 9; i++) q.add(group(i, 1000));
        assertTrue(MatchmakingSolver.solve(q, 5, 1_000).isEmpty());
        q.add(group(10, 1000));
        Optional<MatchmakingSolver.Result> r = MatchmakingSolver.solve(q, 5, 1_000);
        assertTrue(r.isPresent());
        assertEquals(5, players(r.get().teamA()));
        assertEquals(5, players(r.get().teamB()));
    }

    @Test
    void balancesSolosByRating() {
        List<QueueGroup> q = new ArrayList<>();
        double[] r = {1400, 1300, 1200, 1100, 1000, 1000, 900, 800, 700, 600};
        for (int i = 0; i < r.length; i++) q.add(group(i, r[i]));
        MatchmakingSolver.Result res = MatchmakingSolver.solve(q, 5, 200_000).orElseThrow();
        assertTrue(res.difference() <= 1, "difference " + res.difference());
    }

    @Test
    void partiesStayTogether() {
        QueueGroup party = group(0, 1500, 1500, 1500);
        QueueGroup duo = group(1, 800, 800);
        List<QueueGroup> q = new ArrayList<>(List.of(party, duo));
        for (int i = 0; i < 5; i++) q.add(group(2 + i, 1000));
        MatchmakingSolver.Result res = MatchmakingSolver.solve(q, 5, 200_000).orElseThrow();
        boolean partyA = res.teamA().contains(party);
        assertTrue(partyA || res.teamB().contains(party));
        // the strong trio gets the weak duo (best balance possible while keeping both parties whole)
        assertTrue((partyA ? res.teamA() : res.teamB()).contains(duo));
    }

    @Test
    void twoFullPartiesPlayEachOther() {
        QueueGroup p1 = group(0, 1000, 1000, 1000, 1000, 1000);
        QueueGroup p2 = group(1, 2000, 2000, 2000, 2000, 2000);
        MatchmakingSolver.Result res = MatchmakingSolver.solve(List.of(p1, p2), 5, 200_000).orElseThrow();
        assertEquals(List.of(p1), res.teamA());
        assertEquals(List.of(p2), res.teamB());
    }

    @Test
    void impossibleGroupSizesWait() {
        // 4+4+2 = 10 but no split into 5/5 exists
        List<QueueGroup> q = List.of(group(0, 1000, 1000, 1000, 1000), group(1, 1000, 1000, 1000, 1000), group(2, 1000, 1000));
        assertTrue(MatchmakingSolver.solve(q, 5, 200_000).isEmpty());
    }

    @Test
    void oversizedGroupIsIgnored() {
        List<QueueGroup> q = new ArrayList<>();
        q.add(group(0, 1000, 1000, 1000, 1000, 1000, 1000));
        for (int i = 0; i < 10; i++) q.add(group(1 + i, 1000));
        MatchmakingSolver.Result res = MatchmakingSolver.solve(q, 5, 200_000).orElseThrow();
        assertEquals(10, players(res.teamA()) + players(res.teamB()));
        assertFalse(res.teamA().contains(q.getFirst()) || res.teamB().contains(q.getFirst()));
    }

    @Test
    void ratingWindowWidensWithWaiting() {
        List<QueueGroup> q = new ArrayList<>();
        q.add(group(0, 1000));
        for (int i = 0; i < 9; i++) q.add(group(1, 2000));
        // just queued: the 2000s are far outside the oldest player's window, and nine of them are not a match
        assertTrue(MatchmakingSolver.solve(q, 5, 1_000).isEmpty());
        // after ~85 s the window (150 + 10/s) reaches them
        assertTrue(MatchmakingSolver.solve(q, 5, 80_000).isEmpty());
        assertTrue(MatchmakingSolver.solve(q, 5, 86_000).isPresent());
    }

    @Test
    void oldestPlayerIsAlwaysIncluded() {
        List<QueueGroup> q = new ArrayList<>();
        QueueGroup oldest = group(0, 1000);
        q.add(oldest);
        for (int i = 0; i < 15; i++) q.add(group(1 + i, 1000 + i * 5));
        MatchmakingSolver.Result res = MatchmakingSolver.solve(q, 5, 5_000).orElseThrow();
        assertTrue(res.teamA().contains(oldest) || res.teamB().contains(oldest));
    }

    @Test
    void fuzzNeverSplitsGroupsAndAlwaysFillsTeams() {
        Random rnd = new Random(42);
        for (int round = 0; round < 500; round++) {
            List<QueueGroup> q = new ArrayList<>();
            int groups = 1 + rnd.nextInt(16);
            for (int g = 0; g < groups; g++) {
                int size = 1 + (rnd.nextInt(10) < 7 ? 0 : rnd.nextInt(6));
                double[] mmr = new double[size];
                for (int i = 0; i < size; i++) mmr[i] = 500 + rnd.nextInt(1500);
                q.add(group(rnd.nextInt(100_000), mmr));
            }
            int teamSize = 1 + rnd.nextInt(5);
            Optional<MatchmakingSolver.Result> r = MatchmakingSolver.solve(q, teamSize, 200_000);
            if (r.isEmpty()) continue;
            MatchmakingSolver.Result res = r.get();
            assertEquals(teamSize, players(res.teamA()));
            assertEquals(teamSize, players(res.teamB()));
            Set<UUID> seen = new HashSet<>();
            for (QueueGroup g : res.teamA()) assertTrue(q.contains(g) && seen.add(g.id()));
            for (QueueGroup g : res.teamB()) assertTrue(q.contains(g) && seen.add(g.id()));
        }
    }

    @Test
    void largeQueueStaysFast() {
        List<QueueGroup> q = new ArrayList<>();
        Random rnd = new Random(1);
        for (int i = 0; i < 200; i++) q.add(group(i, 800 + rnd.nextInt(400)));
        long t = System.nanoTime();
        assertTrue(MatchmakingSolver.solve(q, 5, 1_000).isPresent());
        assertTrue(System.nanoTime() - t < 2_000_000_000L);
    }
}
