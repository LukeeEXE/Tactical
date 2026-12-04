package dev.tactical.paper.arena;

import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.function.Predicate;

/**
 * Whether a player is defusing the bomb right now. While defusing they cannot walk, jump, attack, use utility or
 * weapons, and take no knockback ({@link ArenaService}); item handlers that also run on already-cancelled clicks ask
 * {@link #blocks(Player)} first.
 */
public final class Defusing {

    static volatile Predicate<UUID> defusing = id -> false;

    private Defusing() {
    }

    public static boolean is(UUID player) {
        return defusing.test(player);
    }

    /** True (with an action bar note) when the player is defusing and may not use items. */
    public static boolean blocks(Player p) {
        if (!is(p.getUniqueId())) return false;
        dev.tactical.paper.hud.ActionBars.status(p, net.kyori.adventure.text.Component.text("You cannot do that while defusing",
                net.kyori.adventure.text.format.NamedTextColor.RED), 20);
        return true;
    }
}
