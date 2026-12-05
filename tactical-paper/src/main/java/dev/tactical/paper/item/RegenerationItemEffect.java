package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import org.bukkit.Color;
import org.bukkit.Particle;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.List;
import java.util.Optional;

/**
 * {@code { type: regeneration, hearts: 1.33, duration-ticks: 80 }} (positive): heals exactly {@code hearts} hearts,
 * gradually, spread evenly over {@code duration-ticks} (pink regeneration swirls while it heals). Unlike vanilla
 * Regeneration it stacks: on a pulsing potion every pulse adds its own share, so standing in all {@code pulses} heals
 * {@code pulses} x {@code hearts} and leaving early heals only the pulses you were in.
 */
public record RegenerationItemEffect(double hearts, int durationTicks, Polarity polarity) implements ItemEffect {

    /** How often a share of the healing is given. */
    private static final int STEP_TICKS = 5;
    private static final Color PINK = Color.fromRGB(0xCD5CAB);

    static Optional<ItemEffect> parse(ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "hearts", "duration-ticks", "polarity"));
        return Optional.of(new RegenerationItemEffect(n.number("hearts", 1, 0.25, 20),
                n.integer("duration-ticks", 80, STEP_TICKS, 1200), Polarity.POSITIVE));
    }

    @Override
    public String type() {
        return "regeneration";
    }

    @Override
    public int level() {
        return 1;
    }

    @Override
    public void apply(Player target, Player source) {
        heal(target, 1.0);
    }

    /** Heals {@code hearts} x {@code factor} hearts over the duration. */
    void heal(Player target, double factor) {
        if (target.isDead() || factor <= 0) return;
        int steps = Math.max(1, durationTicks / STEP_TICKS);
        double perStep = hearts * 2 * factor / steps;
        new BukkitRunnable() {
            int left = steps;

            @Override
            public void run() {
                if (left-- <= 0 || !target.isOnline() || target.isDead()
                        || target.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
                    cancel();
                    return;
                }
                var max = target.getAttribute(Attribute.MAX_HEALTH);
                double cap = max != null ? max.getValue() : 20.0;
                if (target.getHealth() < cap) target.setHealth(Math.min(cap, target.getHealth() + perStep));
                if (left % 2 == 0) target.getWorld().spawnParticle(Particle.ENTITY_EFFECT, target.getLocation().add(0, 1.0, 0),
                        2, 0.3, 0.5, 0.3, 0, PINK);
            }
        }.runTaskTimer(JavaPlugin.getProvidingPlugin(RegenerationItemEffect.class), STEP_TICKS, STEP_TICKS);
    }
}
