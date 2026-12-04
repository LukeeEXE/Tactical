package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Optional;

/**
 * {@code { type: revive }} (positive, on a thrown potion): when the burst reaches the spot where a teammate died, the
 * nearest one comes back there, with what they still had: their utility, and their melee / ranged weapon if it is
 * still lying where they died. It does nothing to living players. See {@code ArenaService#revive}.
 */
public record ReviveItemEffect(Polarity polarity) implements ItemEffect {

    static Optional<ItemEffect> parse(ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "polarity"));
        return Optional.of(new ReviveItemEffect(Polarity.POSITIVE));
    }

    @Override
    public String type() {
        return "revive";
    }

    @Override
    public int durationTicks() {
        return 0;
    }

    @Override
    public int level() {
        return 1;
    }

    @Override
    public void apply(Player target, Player source) {
        // works on the burst's location, not on players (ThrowableService#explode)
    }
}
