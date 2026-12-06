package dev.tactical.paper.profile;

import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** What the profile screen does with other services (parties, friends, the menu refresh), set when wiring. */
public record ProfileActions(Predicate<UUID> busy, BiPredicate<UUID, UUID> areFriends, BiConsumer<Player, UUID> inviteToParty,
                             BiConsumer<Player, String> addFriend, Consumer<Player> refresh) {
}
