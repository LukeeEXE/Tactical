package dev.tactical.paper.lobby;

import dev.tactical.paper.core.Service;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Lobby hotbar: slot 1 opens the Play menu, slot 2 the friends list, slot 3 your profile, slot 9 (only while queued) leaves the queue.
 * The items cannot be moved, dropped or swapped, and are only there for players in the lobby (not in a match, not
 * spectating, not in creative / spectator mode such as map builders).
 */
public final class LobbyHotbar implements Service, Listener {

    public static final int PLAY_SLOT = 0, FRIENDS_SLOT = 1, PROFILE_SLOT = 2, LEAVE_SLOT = 8;
    private static final NamespacedKey KEY = new NamespacedKey("tactical", "lobby_item");

    /** What the items do (set before enable). */
    public record Actions(Predicate<UUID> inLobby, Predicate<UUID> queued, Consumer<Player> play, Consumer<Player> friends,
                          Consumer<Player> profile, Consumer<Player> leave) {
    }

    private final Plugin plugin;
    private Actions actions;
    private BukkitTask task;

    public LobbyHotbar(Plugin plugin) {
        this.plugin = plugin;
    }

    public void setActions(Actions actions) {
        this.actions = actions;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::sync, 10L, 10L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        for (Player p : Bukkit.getOnlinePlayers()) strip(p);
    }

    private static ItemStack item(String id, Material m, Key model, String name, NamedTextColor color, String lore) {
        ItemStack i = new ItemStack(m);
        i.setData(DataComponentTypes.ITEM_MODEL, model);
        i.editMeta(meta -> {
            meta.displayName(Component.text(name, color).decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(Component.text(lore, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
            meta.getPersistentDataContainer().set(KEY, PersistentDataType.STRING, id);
        });
        return i;
    }

    private static final ItemStack PLAY = item("play", Material.PAPER, Key.key("tactical", "play_arrow_right"),
            "Play", NamedTextColor.GREEN, "Right-click to choose a mode");
    private static final ItemStack FRIENDS = item("friends", Material.PAPER, Key.key("tactical", "lobby_friends"),
            "Friends", NamedTextColor.AQUA, "Right-click to open your friends list");
    private static final ItemStack LEAVE = item("leave", Material.BARRIER, Key.key("minecraft", "barrier"),
            "Leave queue", NamedTextColor.RED, "Right-click to leave the queue");

    /** The profile item: the player's own head. */
    private static ItemStack profileItem(Player p) {
        ItemStack i = item("profile", Material.PLAYER_HEAD, Key.key("tactical", "player_head"), "Profile", NamedTextColor.GOLD,
                "Right-click to open your profile");
        i.setData(DataComponentTypes.PROFILE, io.papermc.paper.datacomponent.item.ResolvableProfile.resolvableProfile(p.getPlayerProfile()));
        return i;
    }

    private static String idOf(ItemStack i) {
        if (i == null || !i.hasItemMeta()) return null;
        return i.getItemMeta().getPersistentDataContainer().get(KEY, PersistentDataType.STRING);
    }

    private boolean eligible(Player p) {
        return actions != null && actions.inLobby().test(p.getUniqueId())
                && p.getGameMode() != GameMode.CREATIVE && p.getGameMode() != GameMode.SPECTATOR;
    }

    private void sync() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (dev.tactical.paper.profile.ProfileUi.viewing(p.getUniqueId())) continue; // inventory put aside for the screen
            if (!eligible(p)) {
                strip(p);
                continue;
            }
            PlayerInventory inv = p.getInventory();
            place(inv, PLAY_SLOT, PLAY, "play");
            place(inv, FRIENDS_SLOT, FRIENDS, "friends");
            if (!"profile".equals(idOf(inv.getItem(PROFILE_SLOT)))) place(inv, PROFILE_SLOT, profileItem(p), "profile");
            if (actions.queued().test(p.getUniqueId())) place(inv, LEAVE_SLOT, LEAVE, "leave");
            else if ("leave".equals(idOf(inv.getItem(LEAVE_SLOT)))) inv.setItem(LEAVE_SLOT, null);
        }
    }

    private static void place(PlayerInventory inv, int slot, ItemStack item, String id) {
        if (id.equals(idOf(inv.getItem(slot)))) return;
        for (int s = 0; s < inv.getSize(); s++) if (id.equals(idOf(inv.getItem(s)))) inv.setItem(s, null); // stray copies
        inv.setItem(slot, item.clone());
    }

    private static void strip(Player p) {
        PlayerInventory inv = p.getInventory();
        for (int s = 0; s < inv.getSize(); s++) if (idOf(inv.getItem(s)) != null) inv.setItem(s, null);
    }

    private void use(Player p, String id) {
        switch (id) {
            case "play" -> actions.play().accept(p);
            case "friends" -> actions.friends().accept(p);
            case "profile" -> actions.profile().accept(p);
            case "leave" -> actions.leave().accept(p);
            default -> { }
        }
    }

    // ------------------------------------------------------------------ the items stay where they are

    @EventHandler(priority = EventPriority.LOW)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() == Action.PHYSICAL) return;
        String id = idOf(e.getItem());
        if (id == null) return;
        e.setCancelled(true);
        if (e.getAction() == Action.RIGHT_CLICK_AIR || e.getAction() == Action.RIGHT_CLICK_BLOCK) use(e.getPlayer(), id);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onClick(InventoryClickEvent e) {
        boolean ours = idOf(e.getCurrentItem()) != null || idOf(e.getCursor()) != null;
        if (!ours && e.getHotbarButton() >= 0 && e.getWhoClicked() instanceof Player p) ours = idOf(p.getInventory().getItem(e.getHotbarButton())) != null;
        if (ours) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onDrag(InventoryDragEvent e) {
        if (idOf(e.getOldCursor()) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onDrop(PlayerDropItemEvent e) {
        if (idOf(e.getItemDrop().getItemStack()) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        if (idOf(e.getMainHandItem()) != null || idOf(e.getOffHandItem()) != null) e.setCancelled(true);
    }
}
