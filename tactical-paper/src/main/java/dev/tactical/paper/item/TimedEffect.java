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
 *   <li>{@code suppression} (negative, 200): the player hears nothing but a low ringing, is slowed and their screen
 *       wobbles (nausea);</li>
 *   <li>{@code constraining} (negative, 150): the player cannot use utility (shown as item cooldowns);</li>
 *   <li>{@code vulnerability} (negative, 160): hits on the player deal 25% more damage;</li>
 *   <li>{@code weakness} (negative, 160): the player's hits deal 25% less damage and they mine 75% slower;</li>
 *   <li>{@code revealing} (glowing throwable / shot, {@code radius} 15): opponents within the radius of the burst (or
 *       the user) and not behind blocks glow for the user's team for 1 s, and again (re-checked) 5 s later;</li>
 *   <li>{@code weaving} (negative, instant): 2-3 cobwebs appear in the 3x3 area around the player;</li>
 *   <li>{@code levitation} (negative, 50): floats about 2 blocks up, no fall damage on the way down;</li>
 *   <li>{@code illusion} (negative, 150): the player sees full health, no health bars or lines of anyone, and the
 *       utility they had when the buy phase ended;</li>
 *   <li>{@code freezing} (negative, 70): slides like on blue ice, half jump height, 0.5 hearts every 2 s, frozen
 *       hearts and the powdered snow overlay.</li>
 *   <li>{@code tethering} (negative, 60, {@code radius} 4): leashed to where it hit them; going further than the leash
 *       pulls them back.</li>
 *   <li>{@code siphoning} (negative, 100): loses 1 heart a second, and whoever applied it heals that much.</li>
 *   <li>{@code trailing} (negative, 160): leaves a particle trail behind them that stays until it ends.</li>
 *   <li>{@code mimic} (positive, 200): to opponents they look like one of the opponents (skin, name, glow, armour
 *       colour); only visual.</li>
 * </ul>
 * {@code polarity} can be set on each ({@code { type: recalling, polarity: negative }} sends an opponent back).
 */
public record TimedEffect(Kind kind, int durationTicks, Polarity polarity, double radius) implements ItemEffect {

    public enum Kind {
        RECALLING(200, Polarity.POSITIVE), SUPPRESSION(200, Polarity.NEGATIVE), CONSTRAINING(150, Polarity.NEGATIVE),
        VULNERABILITY(160, Polarity.NEGATIVE), WEAKNESS(160, Polarity.NEGATIVE), REVEALING(120, Polarity.NEGATIVE),
        WEAVING(0, Polarity.NEGATIVE), LEVITATION(50, Polarity.NEGATIVE), ILLUSION(150, Polarity.NEGATIVE),
        FREEZING(70, Polarity.NEGATIVE), TETHERING(60, Polarity.NEGATIVE), SIPHONING(100, Polarity.NEGATIVE),
        TRAILING(160, Polarity.NEGATIVE), MIMIC(200, Polarity.POSITIVE);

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
        n.warnUnknownKeys(kind == Kind.REVEALING ? List.of("type", "radius", "polarity")
                : kind == Kind.TETHERING ? List.of("type", "duration-ticks", "radius", "polarity")
                : List.of("type", "duration-ticks", "polarity"));
        int ticks = kind == Kind.WEAVING || kind == Kind.REVEALING ? kind.defaultTicks
                : n.integer("duration-ticks", kind.defaultTicks, 1, 20 * 60 * 5);
        double radius = kind == Kind.REVEALING ? n.number("radius", 15, 1, 64)
                : kind == Kind.TETHERING ? n.number("radius", 4, 1, 16) : 0; // tethering: the leash length
        return Optional.of(new TimedEffect(kind, ticks, n.enumValue("polarity", Polarity.class, kind.defaultPolarity), radius));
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
        if (t == null) return;
        if (kind == Kind.REVEALING) t.reveal(source.getLocation().add(0, 1.0, 0), source, radius); // a shot: around the user
        else t.apply(kind, target, source, durationTicks, radius);
    }
}
