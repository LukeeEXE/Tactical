package dev.tactical.paper.social;

import net.kyori.adventure.text.Component;

import java.util.UUID;

/**
 * Player titles (a later feature): whatever provides them registers here, and every place that shows a player in the
 * social screens (friends menu, friend notices, requests) puts the title in front of the name. Until then there is
 * no title and names show as they are.
 */
public final class PlayerTitles {

    @FunctionalInterface
    public interface Provider {
        /** The player's title, or {@link Component#empty()} for none. Called on the main thread. */
        Component title(UUID player);
    }

    private static volatile Provider provider = id -> Component.empty();

    private PlayerTitles() {
    }

    public static void setProvider(Provider p) {
        provider = p == null ? id -> Component.empty() : p;
    }

    public static Component title(UUID player) {
        Component t = provider.title(player);
        return t == null ? Component.empty() : t;
    }

    /** "[title] name", or just the name without a title. */
    public static Component decorate(UUID player, Component name) {
        Component t = title(player);
        return t.equals(Component.empty()) ? name : Component.text().append(t).append(Component.space()).append(name).build();
    }
}
