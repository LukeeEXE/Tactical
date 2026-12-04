package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Optional;

/**
 * {@code { type: mirage, duration-ticks: 150 }} (positive, usually a shot): a clone of the user (skin, armour, held
 * items, name tag) sprint-jumps the way they are looking for up to {@code duration-ticks} (7.5 s); the first hit of anything
 * makes it burst into a flash (opponents who see it are blinded). See {@link Doubles}.
 */
public record MirageItemEffect(int durationTicks, Polarity polarity) implements ItemEffect {

    static Optional<ItemEffect> parse(ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "duration-ticks", "polarity"));
        return Optional.of(new MirageItemEffect(n.integer("duration-ticks", 150, 10, 20 * 30),
                n.enumValue("polarity", Polarity.class, Polarity.POSITIVE)));
    }

    @Override
    public String type() {
        return "mirage";
    }

    @Override
    public int level() {
        return 1;
    }

    @Override
    public void apply(Player target, Player source) {
        Doubles d = Doubles.get();
        if (d != null) d.mirage(target, durationTicks);
    }
}
