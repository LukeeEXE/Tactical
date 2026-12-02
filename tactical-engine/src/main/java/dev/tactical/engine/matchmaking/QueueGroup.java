package dev.tactical.engine.matchmaking;

import java.util.List;
import java.util.UUID;

/**
 * Players who queued together (a solo player or a party). A group is never split: all of it ends up on one team.
 *
 * @param id       stable id of the queue entry
 * @param players  the players, at least one
 * @param mmr      hidden matchmaking rating of each player, same order as {@code players}
 * @param queuedAt when the group joined the queue (milliseconds, any clock as long as it is the same for all groups)
 */
public record QueueGroup(UUID id, List<UUID> players, List<Double> mmr, long queuedAt) {

    public QueueGroup {
        players = List.copyOf(players);
        mmr = List.copyOf(mmr);
        if (players.isEmpty()) throw new IllegalArgumentException("a queue group needs at least one player");
        if (players.size() != mmr.size()) throw new IllegalArgumentException("one rating per player");
    }

    public int size() {
        return players.size();
    }

    public double totalMmr() {
        double t = 0;
        for (double m : mmr) t += m;
        return t;
    }

    public double averageMmr() {
        return totalMmr() / size();
    }
}
