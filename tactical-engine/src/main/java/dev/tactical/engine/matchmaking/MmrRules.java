package dev.tactical.engine.matchmaking;

/**
 * Hidden matchmaking rating (MMR), one per player per mode. Elo-style: the result is compared with what the two teams'
 * average ratings predicted, so beating a stronger team gains more than beating a weaker one. A player's own
 * performance (their share of the team's score) scales the change a little: carrying a win gains more, a strong game in
 * a loss loses less. New players move faster for their first {@link #PLACEMENT_MATCHES} matches. Never shown to players.
 */
public final class MmrRules {

    public static final double START = 1000;
    public static final int PLACEMENT_MATCHES = 10;
    public static final double K_PLACEMENT = 48;
    public static final double K = 24;
    /** How much performance can scale a change: ±25%. */
    public static final double PERFORMANCE_WEIGHT = 0.25;
    public static final double MIN = 0;

    private MmrRules() {
    }

    /** Chance (0..1) that a team with average {@code own} beats one with average {@code opponent}. */
    public static double expected(double own, double opponent) {
        return 1.0 / (1.0 + Math.pow(10, (opponent - own) / 400.0));
    }

    /**
     * Rating change for one player.
     *
     * @param ownAverage      their team's average rating before the match
     * @param opponentAverage the other team's average before the match
     * @param won             whether their team won (a draw is not possible)
     * @param matchesPlayed   rated matches they had played in this mode before this one
     * @param performance     their score relative to their team's average score (1 = average; 0 = nothing; clamped to 0..2)
     */
    public static double change(double ownAverage, double opponentAverage, boolean won, int matchesPlayed, double performance) {
        double k = matchesPlayed < PLACEMENT_MATCHES ? K_PLACEMENT : K;
        double base = k * ((won ? 1 : 0) - expected(ownAverage, opponentAverage));
        double p = Double.isFinite(performance) ? Math.max(0, Math.min(2, performance)) : 1;
        double factor = (p - 1) * PERFORMANCE_WEIGHT; // -0.25 .. +0.25
        return won ? base * (1 + factor) : base * (1 - factor);
    }

    public static double apply(double rating, double change) {
        return Math.max(MIN, rating + change);
    }
}
