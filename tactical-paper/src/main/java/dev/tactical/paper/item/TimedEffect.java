package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The custom effects run by {@link TimedEffects}, one YAML type each:
 * <ul>
 *   <li>{@code recalling} (positive, 200): after the duration the player is teleported back to where they got it; the
 *       XP bar counts down;</li>
 *   <li>{@code suppression} (negative, 200): the player hears nothing but a low ringing;</li>
 *   <li>{@code constraining} (negative, 150): the player cannot use utility;</li>
 *   <li>{@code vulnerability} (negative, 160): hits on the player deal 25% more damage;</li>
 *   <li>{@code weakness} (negative, 160): the player's hits deal 25% less damage and they mine 75% slower;</li>
 *   <li>{@code seeking} (positive): opponents within 15 blocks glow for the player for 1 s, and again 5 s later;</li>
 *   <li>{@code weaving} (negative, instant): 2-3 cobwebs appear in the 3x3 area around the player.</li>
 * </ul>
 * {@code polarity} can be set on each ({@code { type: recalling, polarity: negative }} sends an opponent back).
 */
public record TimedEffect(Kind kind, int durationTicks, Polarity polarity) implements ItemEffect {

    public enum Kind {
        RECALLING(200, Polarity.POSITIVE), SUPPRESSION(200, Polarity.NEGATIVE), CONSTRAINING(150, Polarity.NEGATIVE),
        VULNERABILITY(160, Polarity.NEGATIVE), WEAKNESS(160, Polarity.NEGATIVE), SEEKING(120, Polarity.POSITIVE),
        WEAVING(0, Polarity.NEGATIVE);

        final int defaultTicks;
        final Polarity defaultPolarity;

        Kind(int defaultTicks, Polarity defaultPolarity) {
            this.defaultTicks = defaultTicks;
            this.defaultPolarity = defaultPolarity;
        }

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    static ItemEffects.Parser parser(Kind kind) {
        return n -> parse(n, kind);
    }

    private static Optional<ItemEffect> parse(ConfigNode n, Kind kind) {
        n.warnUnknownKeys(List.of("type", "duration-ticks", "polarity"));
        int ticks = kind == Kind.WEAVING || kind == Kind.SEEKING ? kind.defaultTicks
                : n.integer("duration-ticks", kind.defaultTicks, 1, 20 * 60 * 5);
        return Optional.of(new TimedEffect(kind, ticks, n.enumValue("polarity", Polarity.class, kind.defaultPolarity)));
    }

    @Override
    public String type() {
        return kind.id();
    }

    @Override
    public int level() {
        return 1;
    }

    @Override
    public void apply(Player target, Player source) {
        TimedEffects t = TimedEffects.get();
        if (t != null) t.apply(kind, target, source, durationTicks);
    }
}
