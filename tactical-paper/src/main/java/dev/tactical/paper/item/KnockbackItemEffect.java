package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.List;
import java.util.Optional;

/**
 * {@code { type: knockback, distance: 7.5, lift: 0.42 }}: launches the target backwards (away from where they are
 * looking) about {@code distance} blocks on flat ground; looking down launches them upwards. Negative by default.
 */
public record KnockbackItemEffect(double distance, double lift, Polarity polarity) implements ItemEffect {

    static Optional<ItemEffect> parse(ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "distance", "lift", "polarity"));
        double distance = n.number("distance", 7.5, 0.5, 40);
        double lift = n.number("lift", 0.42, 0, 2);
        return Optional.of(new KnockbackItemEffect(distance, lift, n.enumValue("polarity", Polarity.class, Polarity.NEGATIVE)));
    }

    @Override
    public String type() {
        return "knockback";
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
        CustomEffects.playEffectSound(target, "knockback");
        // Away from where they look, in 3D: looking straight ahead pushes them back, looking down launches them up
        // (looking up only pushes back, never into the ground).
        Vector look = target.getLocation().getDirection();
        Vector back = look.clone().multiply(-1);
        double flat = Math.sqrt(back.getX() * back.getX() + back.getZ() * back.getZ()); // 1 looking ahead, 0 straight down
        // Airborne for ~t ticks with this lift; horizontal speed decays x0.91 per tick in the air, so the speed that
        // covers `distance` is distance * 0.09 / (1 - 0.91^t), minus a little for the slide after landing.
        int air = airTicks(lift);
        double speed = distance * 0.09 / (1 - Math.pow(0.91, air)) * 0.93;
        double up = Math.max(0, back.getY()) * speed * 1.1; // straight down: about as high as the push is long
        Vector v = new Vector(back.getX() * speed, lift * flat + up, back.getZ() * speed);
        target.setVelocity(v);
        CustomEffects.noFallDamageUntilLanded(target); // the launch never hurts on landing
    }

    /** Ticks until a jump with this upward speed lands again (gravity 0.08, drag 0.98). */
    static int airTicks(double vy) {
        double y = 0, v = vy;
        for (int t = 1; t < 200; t++) {
            y += v;
            v = (v - 0.08) * 0.98;
            if (y <= 0) return Math.max(1, t);
        }
        return 200;
    }
}
