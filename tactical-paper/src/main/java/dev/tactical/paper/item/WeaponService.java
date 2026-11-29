package dev.tactical.paper.item;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * Weapon items ({@code type: weapon}): extra arrow damage ({@code arrow-damage-bonus}, carried by the arrow), no
 * offhand ({@code offhand: false}: F, inventory clicks and drags into the offhand are refused), and 1.8-style blocking
 * ({@code block}): while the sword is raised, melee hits deal {@code melee} less, projectiles {@code projectiles} less
 * and knockback is {@code knockback} weaker.
 */
final class WeaponService implements Listener {

    private static final int OFFHAND_SLOT = 40;

    private final ItemService items;
    private final NamespacedKey arrowBonus;

    WeaponService(Plugin plugin, ItemService items) {
        this.items = items;
        this.arrowBonus = new NamespacedKey(plugin, "arrow_bonus");
    }

    private ItemDefinition.Weapon weapon(ItemStack item) {
        return items.definitionOf(item).map(ItemDefinition::weapon).orElse(null);
    }

    // ------------------------------------------------------------------ arrow damage

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShoot(EntityShootBowEvent e) {
        ItemDefinition.Weapon w = weapon(e.getBow());
        if (w == null || w.arrowBonus() <= 0 || !(e.getProjectile() instanceof AbstractArrow arrow)) return;
        arrow.getPersistentDataContainer().set(arrowBonus, PersistentDataType.DOUBLE, w.arrowBonus());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof AbstractArrow arrow) {
            Double bonus = arrow.getPersistentDataContainer().get(arrowBonus, PersistentDataType.DOUBLE);
            if (bonus != null) e.setDamage(e.getDamage() + bonus);
        }
        // blocking with a great sword
        if (!(e.getEntity() instanceof Player victim) || !victim.isBlocking()) return;
        ItemDefinition.Weapon w = weapon(victim.getInventory().getItemInMainHand());
        if (w == null || w.block() == null) return;
        double cut = e.getDamager() instanceof org.bukkit.entity.Projectile ? w.block().projectiles() : w.block().melee();
        e.setDamage(e.getDamage() * (1 - cut));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onKnockback(io.papermc.paper.event.entity.EntityKnockbackEvent e) {
        if (!(e.getEntity() instanceof Player victim) || !victim.isBlocking()) return;
        ItemDefinition.Weapon w = weapon(victim.getInventory().getItemInMainHand());
        if (w == null || w.block() == null) return;
        e.setKnockback(e.getKnockback().multiply(1 - w.block().knockback()));
    }

    // ------------------------------------------------------------------ no offhand

    private boolean mainOnly(ItemStack item) {
        ItemDefinition.Weapon w = weapon(item);
        return w != null && !w.offhand();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        if (mainOnly(e.getOffHandItem())) e.setCancelled(true); // the item that would go to the offhand
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        boolean offhandSlot = e.getClickedInventory() == p.getInventory() && e.getSlot() == OFFHAND_SLOT;
        if (offhandSlot && mainOnly(e.getCursor())) e.setCancelled(true); // placing it into the offhand slot
        if (e.getClick() == ClickType.SWAP_OFFHAND && mainOnly(e.getCurrentItem())) e.setCancelled(true); // F on it
        if (offhandSlot && e.getClick() == ClickType.NUMBER_KEY
                && mainOnly(p.getInventory().getItem(e.getHotbarButton()))) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player p) || !mainOnly(e.getOldCursor())) return;
        for (int raw : e.getRawSlots()) {
            if (e.getView().convertSlot(raw) == OFFHAND_SLOT && e.getView().getInventory(raw) == p.getInventory()) {
                e.setCancelled(true);
                return;
            }
        }
    }
}
