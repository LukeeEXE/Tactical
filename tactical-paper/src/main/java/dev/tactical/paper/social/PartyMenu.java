package dev.tactical.paper.social;

import dev.tactical.engine.pack.PackBuilder;
import dev.tactical.paper.gui.Menu;
import dev.tactical.paper.gui.MenuView;
import dev.tactical.paper.hud.TextOffsets;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The party menu: friends header (player icon, "PARTY"), the party panel (five player boxes, the leader always in the
 * red one) and two buttons: DISBAND (LEAVE for members) and TELEPORT (the leader asks everyone to come to them).
 * Hovering a member shows the same card as the friends menu; shift + right-click sends a friend request, the leader's
 * left-click kicks. Clicking an empty box opens the friends menu to invite someone (leader, or without a party).
 */
final class PartyMenu extends Menu {

    private static final int[] SLOTS = {18, 20, 22, 24, 26};
    private static final int[] LEFT_BUTTON = {46, 47, 48}, RIGHT_BUTTON = {50, 51, 52};
    private static final TextColor HEADER_TEXT = TextColor.color(0xE4E8FA);

    private final PartyService parties;
    private final FriendService friends;
    private final FriendsMenu.Context ctx;
    private final UUID viewerId;

    PartyMenu(PartyService parties, FriendService friends, FriendsMenu.Context ctx, UUID viewer) {
        this.parties = parties;
        this.friends = friends;
        this.ctx = ctx;
        this.viewerId = viewer;
    }

    @Override
    public int rows() {
        return 6;
    }

    @Override
    public Component title(Player viewer) {
        Key font = Key.key("tactical", "gui_shop");
        java.util.function.Function<Character, Component> glyph = c -> Component.text(String.valueOf(c)).font(font);
        return Component.text()
                .append(TextOffsets.space(-8 - 18))                        // x -18
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_HEADER))       // 212 + 1 -> x 195
                .append(TextOffsets.space(-195 - 12))                      // x -12
                .append(glyph.apply(PackBuilder.GUI_PARTY_BODY))           // 200 + 1 -> x 189
                .append(TextOffsets.space(-189 - 18))                      // x -18
                .append(glyph.apply(PackBuilder.GUI_FRIENDS_FOOTER))       // 212 + 1 -> x 195
                .append(TextOffsets.space(-11 - 195))                      // x -11: header icon box
                .append(glyph.apply(PackBuilder.GUI_KIT_ICON))             // player icon -> x 6
                .append(TextOffsets.space(19 - 6))                         // x 19
                .append(Component.text("PARTY", HEADER_TEXT).font(Key.key("tactical", "pinch_up_14")))
                .build()
                .color(NamedTextColor.WHITE)
                .shadowColor(ShadowColor.none());
    }

    @Override
    public void onOpen(Player viewer) {
        dev.tactical.paper.item.SmokeVeil.cover(viewer, 54);
    }

    @Override
    public void onClose(Player viewer) {
        Bukkit.getScheduler().runTask(org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(PartyMenu.class), () -> {
            if (viewer.isOnline()) dev.tactical.paper.item.SmokeVeil.uncover(viewer);
        });
    }

    private ItemStack item(String model, Component name, List<Component> lore) {
        ItemStack i = ctx.icons().icon("ui.info", name.decoration(TextDecoration.ITALIC, false), lore);
        i.setData(DataComponentTypes.ITEM_MODEL, Key.key("tactical", model));
        return i;
    }

    private ItemStack hidden() {
        ItemStack i = item("blank", Component.empty(), List.of());
        i.setData(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
        return i;
    }

    @Override
    public void render(Player viewer, MenuView view) {
        PartyService.Party party = parties.partyOf(viewerId).orElse(null);
        List<UUID> members = party == null ? List.of(viewerId) : party.members();
        boolean leader = party == null || party.leader().equals(viewerId);
        for (int i = 0; i < SLOTS.length; i++) {
            if (i < members.size()) {
                UUID id = members.get(i);
                view.set(SLOTS[i], card(viewer, id, i == 0, leader), click -> onMemberClick(viewer, id, click));
            } else if (leader) {
                int pending = party == null ? 0 : party.invites().size();
                List<Component> lore = new ArrayList<>();
                lore.add(PlayerCard.plain("Opens your friends list", NamedTextColor.GRAY));
                if (pending > 0) lore.add(PlayerCard.plain(pending + " invite" + (pending == 1 ? "" : "s") + " pending", NamedTextColor.GRAY));
                view.set(SLOTS[i], item("blank", PlayerCard.plain("Invite a friend", NamedTextColor.GREEN), lore), click -> {
                    viewer.playSound(viewer, Sound.UI_BUTTON_CLICK, 0.5f, 1.4f);
                    friends.openMenu(viewer, true);
                });
            }
        }
        if (party != null) {
            String label = leader ? "party_label_disband" : "party_label_leave";
            ItemStack left = item(label, PlayerCard.plain(leader ? "Disband the party" : "Leave the party", NamedTextColor.RED),
                    List.of(PlayerCard.plain(leader ? "Everyone leaves the party" : "You leave the party", NamedTextColor.GRAY)));
            setButton(view, LEFT_BUTTON, left, () -> {
                if (leader) parties.disband(viewer);
                else parties.leave(viewer);
            });
            ItemStack right = leader
                    ? item("party_label_teleport", PlayerCard.plain("Teleport party to you", NamedTextColor.AQUA),
                    List.of(PlayerCard.plain("Asks every member in the lobby", NamedTextColor.GRAY), PlayerCard.plain("to teleport to you", NamedTextColor.GRAY)))
                    : item("party_label_teleport_off", PlayerCard.plain("Teleport party", NamedTextColor.GRAY),
                    List.of(PlayerCard.plain("Only the party leader can do this", NamedTextColor.DARK_GRAY)));
            setButton(view, RIGHT_BUTTON, right, () -> {
                if (leader) parties.teleportRequest(viewer);
            });
        }
    }

    /** A 3-slot button: the label on the middle slot, invisible hit areas either side. */
    private void setButton(MenuView view, int[] slots, ItemStack label, Runnable action) {
        for (int s : slots) {
            view.set(s, s == slots[1] ? label : hidden(), click -> {
                action.run();
                Bukkit.getScheduler().runTask(org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(PartyMenu.class), () -> {
                    Player p = Bukkit.getPlayer(viewerId);
                    if (p != null) ctx.menus().refresh(p);
                });
            });
        }
    }

    private ItemStack card(Player viewer, UUID id, boolean isLeader, boolean viewerLeads) {
        Player p = Bukkit.getPlayer(id);
        String name = p != null ? p.getName() : "?";
        FriendService.Friend f = friends.friendsOf(viewerId).stream().filter(x -> x.id().equals(id)).findFirst().orElse(null);
        PlayerCard.State st = PlayerCard.state(ctx, id);
        List<Component> lore = PlayerCard.lore(ctx, id, f == null ? 1 : f.level(), f == null ? 0 : f.lastSeen(), st);
        lore.add(0, PlayerCard.plain(isLeader ? "Party leader" : "Party member", isLeader ? NamedTextColor.RED : NamedTextColor.GRAY));
        boolean self = id.equals(viewerId);
        if (!self) {
            List<Component> hints = new ArrayList<>();
            if (viewerLeads) hints.add(PlayerCard.left("to kick from the party"));
            if (!friends.areFriends(viewerId, id)) {
                hints.add(friends.requested(viewerId, id) ? PlayerCard.plain("Friend request sent", NamedTextColor.DARK_GRAY)
                        : PlayerCard.shiftRight("to send a friend request"));
            }
            if (!hints.isEmpty()) {
                lore.add(Component.empty());
                lore.addAll(hints);
            }
        }
        return PlayerCard.head(ctx, id, name, st, lore);
    }

    private void onMemberClick(Player viewer, UUID id, ClickType click) {
        if (id.equals(viewerId)) return;
        if (click == ClickType.SHIFT_RIGHT) {
            Player t = Bukkit.getPlayer(id);
            if (t != null && !friends.areFriends(viewerId, id) && !friends.requested(viewerId, id)) friends.sendRequest(viewer, t.getName());
        } else if (click == ClickType.LEFT && parties.isLeader(viewerId)) {
            parties.kick(viewer, id);
        } else {
            return;
        }
        ctx.menus().refresh(viewer);
    }
}
