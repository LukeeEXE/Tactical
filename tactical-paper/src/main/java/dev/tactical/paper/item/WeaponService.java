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

    private final Plugin plugin;
    private final ItemService items;
    private final NamespacedKey arrowBonus, fullCharge;

    WeaponService(Plugin plugin, ItemService items) {
        this.plugin = plugin;
        this.items = items;
        this.arrowBonus = new NamespacedKey(plugin, "arrow_bonus");
        this.fullCharge = new NamespacedKey(plugin, "full_charge_damage");
    }

    private ItemDefinition.Weapon weapon(ItemStack item) {
        return items.definitionOf(item).map(ItemDefinition::weapon).orElse(null);
    }

    // ------------------------------------------------------------------ arrow damage

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShoot(EntityShootBowEvent e) {
        ItemDefinition.Weapon w = weapon(e.getBow());
        if (w == null || !(e.getProjectile() instanceof AbstractArrow arrow)) return;
        if (w.arrowBonus() != 0) arrow.getPersistentDataContainer().set(arrowBonus, PersistentDataType.DOUBLE, w.arrowBonus());
        // a bow drawn the whole full-charge time: a faster arrow with fixed damage (before that: the vanilla bow)
        if (w.fullChargeTicks() > 0 && e.getEntity() instanceof org.bukkit.entity.LivingEntity shooter
                && shooter.getActiveItemUsedTime() >= w.fullChargeTicks()) {
            arrow.getPersistentDataContainer().set(fullCharge, PersistentDataType.DOUBLE, w.fullChargeDamage());
            arrow.setVelocity(arrow.getVelocity().multiply(w.fullChargeSpeed()));
            arrow.setCritical(true);
            arrow.getWorld().playSound(arrow.getLocation(), org.bukkit.Sound.ITEM_CROSSBOW_SHOOT, 0.8f, 1.4f);
        }
    }

    /** Fall distance taken away for a no-crit weapon's hit, given back right after it (player -> fall distance). */
    private final java.util.Map<java.util.UUID, Float> heldFall = new java.util.HashMap<>();

    /**
     * Weapons with {@code critical: false} (daggers) never crit: the game only crits while the attacker is falling, so
     * their fall distance is cleared just before the hit is worked out (no crit sound, no crit particles, no bonus)
     * and given back right after it, so landing still hurts as much as it would have.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBeforeAttack(io.papermc.paper.event.player.PrePlayerAttackEntityEvent e) {
        Player p = e.getPlayer();
        if (!(e.getAttacked() instanceof org.bukkit.entity.LivingEntity) || p.getFallDistance() <= 0) return;
        ItemDefinition.Weapon w = weapon(p.getInventory().getItemInMainHand());
        if (w == null || w.critical()) return;
        heldFall.put(p.getUniqueId(), p.getFallDistance());
        p.setFallDistance(0);
        org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> giveFallBack(p)); // in case the hit never lands
    }

    private void giveFallBack(Player p) {
        Float fall = heldFall.remove(p.getUniqueId());
        if (fall != null && !p.isOnGround()) p.setFallDistance(Math.max(p.getFallDistance(), fall));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onAttackLanded(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p) giveFallBack(p);
    }

    /** Fallback: should a no-crit weapon still crit, the hit deals normal damage. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCrit(EntityDamageByEntityEvent e) {
        if (!e.isCritical() || !(e.getDamager() instanceof Player p)) return;
        ItemDefinition.Weapon w = weapon(p.getInventory().getItemInMainHand());
        if (w != null && !w.critical()) e.setDamage(e.getDamage() / 1.5);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof AbstractArrow arrow) {
            Double full = arrow.getPersistentDataContainer().get(fullCharge, PersistentDataType.DOUBLE);
            Double bonus = arrow.getPersistentDataContainer().get(arrowBonus, PersistentDataType.DOUBLE);
            if (full != null && full > 0) e.setDamage(full); // fully drawn: fixed damage, whatever the speed
            else if (bonus != null) e.setDamage(Math.max(0.5, e.getDamage() + bonus)); // may be negative (lighter crossbow)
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
