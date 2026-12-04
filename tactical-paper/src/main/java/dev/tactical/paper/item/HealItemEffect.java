package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Optional;

/**
 * {@code { type: heal, hearts: 1 }} (positive, instant): gives back exactly that many hearts (never above max health).
 * On a pulsing potion every pulse heals once, so {@code pulses} x {@code hearts} is the total.
 */
public record HealItemEffect(double hearts, Polarity polarity) implements ItemEffect {

    static Optional<ItemEffect> parse(ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "hearts", "polarity"));
        return Optional.of(new HealItemEffect(n.number("hearts", 1, 0.5, 20), Polarity.POSITIVE));
    }

    @Override
    public String type() {
        return "heal";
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
        heal(target, 1.0);
    }

    /** Heals {@code hearts} x {@code factor} hearts. */
    void heal(Player target, double factor) {
        if (target.isDead()) return;
        var max = target.getAttribute(Attribute.MAX_HEALTH);
        double cap = max != null ? max.getValue() : 20.0;
        target.setHealth(Math.min(cap, target.getHealth() + hearts * 2 * factor));
        target.getWorld().spawnParticle(org.bukkit.Particle.HEART, target.getLocation().add(0, 2.0, 0), 1, 0.2, 0.1, 0.2, 0);
    }
}
