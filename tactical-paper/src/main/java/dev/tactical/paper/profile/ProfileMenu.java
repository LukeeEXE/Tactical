package dev.tactical.paper.profile;

import dev.tactical.engine.pack.PackBuilder;
import dev.tactical.paper.gui.Menu;
import dev.tactical.paper.gui.MenuView;
import dev.tactical.paper.hud.TextOffsets;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A player's profile: the wide header (player icon, "PROFILE"), the profile card and a footer with three buttons.
 * <pre>
 *   card (5 rows):   col 0-2: the player's head, three slots tall, in the 3x3 box (rows 1-3)
 *                    row 1: level (col 3), ranked rank (col 4, not yet), status (col 5)
 *                    row 2: the equipped title badge across cols 3-5
 *                    row 3: Discord (col 3), region + ping (col 4), playtime (col 5)
 *                    cols 7-8, rows 0-4: weapon skin slots
 *   footer:          invite to party, add friend, trade (player-inventory slots 20 / 22 / 24)
 * </pre>
 * On your own profile, clicking the title badge switches between your titles, the region box between regions, and
 * the head / weapon slots open hats and weapon skins (none released yet).
 */
final class ProfileMenu extends Menu {

    /** Viewers with a profile open (their own inventory is put aside meanwhile). */
    static final Set<UUID> OPEN = ConcurrentHashMap.newKeySet();

    static final int HEAD = 19, LEVEL = 12, RANKED = 13, STATUS = 14, TITLE = 22, DISCORD = 30, REGION = 31, PLAYTIME = 32;
    static final int[] TITLE_SLOTS = {21, 22, 23};
    static final int PARTY_BUTTON = 20, FRIEND_BUTTON = 22, TRADE_BUTTON = 24;

    /** Weapon skin slots: weapon id, the slot outline it shows when no skin is equipped, its name. */
    record WeaponSlot(int slot, String weapon, String outline, String name) {
    }

    static final List<WeaponSlot> WEAPONS = List.of(
            new WeaponSlot(7, "wooden_dagger", "stone_dagger", "Wooden Dagger"), new WeaponSlot(8, "stone_dagger", "stone_dagger", "Stone Dagger"),
            new WeaponSlot(16, "wooden_sword", "sword", "Wooden Sword"), new WeaponSlot(17, "stone_sword", "sword", "Stone Sword"),
            new WeaponSlot(25, "wooden_axe", "axe", "Wooden Axe"), new WeaponSlot(26, "bow", "bow", "Bow"),
            new WeaponSlot(34, "long_bow", "long_bow", "Longbow"), new WeaponSlot(35, "crossbow", "crossbow", "Crossbow"),
            new WeaponSlot(43, "multishot_crossbow", "crossbow", "Multishot Crossbow"), new WeaponSlot(44, "compound_crossbow", "compound", "Compound Crossbow"));

    private static final TextColor HEADER_TEXT = TextColor.color(0xE4E8FA);

    private final ProfileService profiles;
    private final ProfileActions actions;
    private final ProfileService.Profile profile;
    private final UUID viewerId;
    private ItemStack[] stash;

    ProfileMenu(ProfileService profiles, ProfileActions actions, ProfileService.Profile profile, UUID viewer) {
        this.profiles = profiles;
        this.actions = actions;
        this.profile = profile;
        this.viewerId = viewer;
    }

    private boolean own() {
        return profile.id.equals(viewerId);
    }

    @Override
    public int rows() {
        return 5;
    }

    @Override
    public Component title(Player viewer) {
        Key font = Key.key("tactical", "gui_shop");
        java.util.function.Function<Character, Component> glyph = c -> Component.text(String.valueOf(c)).font(font);
        return Component.text()
                .append(TextOffsets.space(-8 - 18))                        // x -18
                .append(glyph.apply(PackBuilder.GUI_PROFILE_HEADER))       // 212 + 1 -> x 195
                .append(TextOffsets.space(-195 - 12))                      // x -12
                .append(glyph.apply(PackBuilder.GUI_PROFILE_BODY))         // 200 + 1 -> x 189
                .append(TextOffsets.space(-189 - 18))                      // x -18
                .append(glyph.apply(PackBuilder.GUI_PROFILE_FOOTER))       // 212 + 1 -> x 195
                .append(TextOffsets.space(-11 - 195))                      // x -11: header icon box
                .append(glyph.apply(PackBuilder.GUI_PROFILE_ICON))         // player icon -> x 6
                .append(TextOffsets.space(19 - 6))                         // x 19
                .append(Component.text("PROFILE", HEADER_TEXT).font(Key.key("tactical", "pinch_up_21"))) // 7 px higher, like the frame
                .build()
                .color(NamedTextColor.WHITE)
                .shadowColor(ShadowColor.none());
    }

    @Override
    public void onOpen(Player viewer) {
        OPEN.add(viewerId);
        PlayerInventory inv = viewer.getInventory();
        stash = new ItemStack[36];
        for (int i = 0; i < 36; i++) {
            stash[i] = inv.getItem(i);
            inv.setItem(i, null);
        }
        renderFooter(viewer);
    }

    @Override
    public void onClose(Player viewer) {
        OPEN.remove(viewerId);
        if (stash == null) return;
        PlayerInventory inv = viewer.getInventory();
        for (int i = 0; i < 36; i++) inv.setItem(i, stash[i]);
        stash = null;
    }

    // ------------------------------------------------------------------ items

    private static Component plain(String s, TextColor c) {
        return Component.text(s, c).decoration(TextDecoration.ITALIC, false);
    }

    private static ItemStack item(String model, Component name, List<Component> lore) {
        ItemStack i = new ItemStack(Material.PAPER);
        i.setData(DataComponentTypes.ITEM_MODEL, Key.key(model.contains(":") ? model : "tactical:" + model));
        i.editMeta(m -> {
            m.displayName(name.decoration(TextDecoration.ITALIC, false));
            if (!lore.isEmpty()) m.lore(lore);
        });
        return i;
    }

    private static ItemStack hidden() {
        ItemStack i = item("blank", Component.empty(), List.of());
        i.setData(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
        return i;
    }

    private void click(Player viewer) {
        viewer.playSound(viewer, Sound.UI_BUTTON_CLICK, 0.5f, 1.4f);
    }

    @Override
    public void render(Player viewer, MenuView view) {
        // head, three slots tall, in the 3x3 box
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        head.setData(DataComponentTypes.PROFILE, ResolvableProfile.resolvableProfile().uuid(profile.id).build());
        head.setData(DataComponentTypes.ITEM_MODEL, Key.key("tactical", "profile_head"));
        List<Component> headLore = new ArrayList<>();
        profiles.rank(profile).ifPresent(r -> headLore.add(plain(r.name(), NamedTextColor.GRAY)));
        if (own()) headLore.add(plain("Click: hats (none released yet)", NamedTextColor.DARK_GRAY));
        head.editMeta(m -> {
            m.displayName(profiles.displayName(profile.id, profile.name).decoration(TextDecoration.ITALIC, false));
            m.lore(headLore);
        });
        view.set(HEAD, head, c -> {
            if (!own()) return;
            click(viewer);
            viewer.sendMessage(Component.text("No hats have been released yet.", NamedTextColor.GRAY));
        });
        // level, ranked rank (later), status
        int lv = Math.max(1, profile.level);
        view.set(LEVEL, item("profile_level_" + Math.min(lv, PackBuilder.PROFILE_MAX_LEVEL_ICON),
                plain("Level " + lv, NamedTextColor.WHITE), List.of()));
        Player online = Bukkit.getPlayer(profile.id);
        boolean busy = online != null && actions.busy().test(profile.id);
        String state = online == null ? "Offline" : busy ? "Busy (in a game or queue)" : "Online";
        if (online != null) view.set(STATUS, item(busy ? "profile_busy" : "profile_online",
                plain(state, busy ? NamedTextColor.GOLD : NamedTextColor.GREEN), List.of()));
        else view.set(STATUS, item("blank", plain("Offline", NamedTextColor.GRAY), List.of()));
        // title badge across three slots
        var title = profiles.title(profile);
        List<Component> titleLore = new ArrayList<>();
        List<ProfileService.Title> owned = profiles.ownedTitles(profile);
        if (own()) {
            titleLore.add(plain(owned.size() + " title" + (owned.size() == 1 ? "" : "s") + " collected", NamedTextColor.GRAY));
            titleLore.add(plain("Click to switch title", NamedTextColor.DARK_GRAY));
        }
        ItemStack badge = title.map(t -> item(t.badgeModel(), plain("Title: " + t.name(), t.nameColor()), titleLore))
                .orElseGet(() -> item("blank", plain("No title", NamedTextColor.GRAY), titleLore));
        for (int s : TITLE_SLOTS) {
            view.set(s, s == TITLE ? badge : hidden(), c -> {
                if (!own()) return;
                click(viewer);
                cycleTitle(viewer, owned, title.map(ProfileService.Title::id).orElse(null));
            });
        }
        // Discord, region (+ ping), playtime
        List<Component> dLore = new ArrayList<>();
        dLore.add(profile.discordName == null ? plain("Not linked", NamedTextColor.GRAY) : plain(profile.discordName, NamedTextColor.WHITE));
        if (own()) dLore.add(plain(profile.discordName == null ? "Link it with /discord link" : "Unlink with /discord unlink", NamedTextColor.DARK_GRAY));
        view.set(DISCORD, item("profile_discord", plain("Discord", TextColor.color(0x5865F2)), dLore));
        ProfileService.Region region = profile.region == null ? null : profiles.regions().get(profile.region);
        List<Component> rLore = new ArrayList<>();
        rLore.add(plain(region == null ? "Not set" : region.name(), region == null ? NamedTextColor.GRAY : NamedTextColor.WHITE));
        if (online != null) {
            int ping = online.getPing();
            rLore.add(plain("Ping: " + ping + " ms", ping < 80 ? NamedTextColor.GREEN : ping < 150 ? NamedTextColor.YELLOW : NamedTextColor.RED));
        }
        if (own()) rLore.add(plain("Click to change region", NamedTextColor.DARK_GRAY));
        ItemStack regionItem = item("profile_region", plain(online == null ? "Region" : "Region (" + online.getPing() + " ms)",
                NamedTextColor.AQUA), rLore);
        view.set(REGION, regionItem, c -> {
            if (!own()) return;
            click(viewer);
            cycleRegion(viewer);
        });
        long minutes = playMinutes();
        view.set(PLAYTIME, item("profile_playtime", plain("Playtime", NamedTextColor.YELLOW),
                List.of(plain(minutes < 0 ? "Unknown" : (minutes / 60) + "h " + (minutes % 60) + "m", NamedTextColor.WHITE))));
        // weapon skins
        for (WeaponSlot w : WEAPONS) {
            String skin = profile.skins.get(w.weapon());
            List<Component> lore = new ArrayList<>();
            lore.add(plain(skin == null ? "Default skin" : "Skin: " + ProfileService.pretty(skin), NamedTextColor.GRAY));
            if (own()) lore.add(plain("Click to change skin", NamedTextColor.DARK_GRAY));
            view.set(w.slot(), item("profile_slot_" + w.outline(), plain(w.name(), NamedTextColor.WHITE), lore), c -> {
                if (!own()) return;
                click(viewer);
                viewer.sendMessage(Component.text("No " + w.name() + " skins have been released yet.", NamedTextColor.GRAY));
            });
        }
    }

    private long playMinutes() {
        try {
            var off = Bukkit.getOfflinePlayer(profile.id);
            return off.getStatistic(Statistic.PLAY_ONE_MINUTE) / 20L / 60L; // the statistic counts ticks
        } catch (RuntimeException ex) {
            return -1;
        }
    }

    private void cycleTitle(Player viewer, List<ProfileService.Title> owned, String current) {
        if (owned.isEmpty()) {
            viewer.sendMessage(Component.text("You have no titles yet.", NamedTextColor.GRAY));
            return;
        }
        int i = -1;
        for (int k = 0; k < owned.size(); k++) if (owned.get(k).id().equals(current)) i = k;
        String next = i + 1 < owned.size() ? owned.get(i + 1).id() : null; // ... then no title, then the first again
        profiles.equipTitle(viewer, next);
        actions.refresh().accept(viewer);
    }

    private void cycleRegion(Player viewer) {
        List<String> ids = new ArrayList<>(profiles.regions().keySet());
        if (ids.isEmpty()) return;
        int i = profile.region == null ? -1 : ids.indexOf(profile.region);
        profiles.setRegion(viewer, ids.get((i + 1) % ids.size()));
        actions.refresh().accept(viewer);
    }

    // ------------------------------------------------------------------ footer (the viewer's own inventory slots)

    private void renderFooter(Player viewer) {
        PlayerInventory inv = viewer.getInventory();
        if (own()) return; // your own profile: nothing to invite or add
        inv.setItem(PARTY_BUTTON, item("profile_button_party", plain("Invite to party", NamedTextColor.GREEN),
                List.of(plain("Invite " + profile.name + " to your party", NamedTextColor.GRAY))));
        boolean friends = actions.areFriends().test(viewerId, profile.id);
        inv.setItem(FRIEND_BUTTON, item("profile_button_friend", plain(friends ? "Already friends" : "Add friend",
                friends ? NamedTextColor.GRAY : NamedTextColor.AQUA), List.of(plain(friends ? profile.name + " is on your friends list"
                : "Send " + profile.name + " a friend request", NamedTextColor.GRAY))));
        inv.setItem(TRADE_BUTTON, item("profile_button_trade", plain("Trade", NamedTextColor.GOLD),
                List.of(plain("Trading is coming soon", NamedTextColor.GRAY))));
    }

    @Override
    public boolean onPlayerSlotClick(Player viewer, int slot, ClickType click) {
        if (own()) return true;
        switch (slot) {
            case PARTY_BUTTON -> {
                click(viewer);
                actions.inviteToParty().accept(viewer, profile.id);
            }
            case FRIEND_BUTTON -> {
                if (actions.areFriends().test(viewerId, profile.id)) return true;
                click(viewer);
                actions.addFriend().accept(viewer, profile.name);
            }
            case TRADE_BUTTON -> {
                click(viewer);
                viewer.sendMessage(Component.text("Trading is coming soon.", NamedTextColor.GRAY));
            }
            default -> { }
        }
        return true;
    }
}
