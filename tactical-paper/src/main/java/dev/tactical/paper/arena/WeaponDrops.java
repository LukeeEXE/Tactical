package dev.tactical.paper.arena;

import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.hud.ChatStyle;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Weapons dropped by eliminated players: their melee and ranged weapon lie on the ground as items nobody can pick up
 * by walking over them. Right-clicking the drop (an interaction entity on it, with a "[right-click] to pick up" tag
 * above) swaps it with your own weapon of that kind, which is dropped in its place. The stacks are copied whole
 * (all components), so anything on the weapon (future skins) comes along. Everything is removed at round start.
 */
public final class WeaponDrops {

    /** Marks the drop's entities (item, interaction, tag) with the drop id. */
    public static final NamespacedKey DROP = new NamespacedKey("tactical", "weapon_drop");

    /** {@code owner}/{@code kind}: whose weapon it was when they died (null for a weapon swapped down later). */
    private record Drop(Item item, Interaction hitbox, TextDisplay tag, UUID owner, Kind kind) {
        void remove() {
            if (tag.isValid()) tag.remove();
            if (hitbox.isValid()) hitbox.remove();
            if (item.isValid()) item.remove();
        }
    }

    private final World world;
    private final Map<UUID, Drop> drops = new HashMap<>(); // by interaction id

    WeaponDrops(World world) {
        this.world = world;
    }

    public enum Kind { MELEE, RANGED }

    /** Told right before a dying player's weapons are dropped (the shop remembers their hotbar first). */
    public static volatile java.util.function.Consumer<Player> beforeDeathDrop = p -> { };

    /** Told about every weapon picked up (the shop carries it into the next round, even after the round ended). */
    public static volatile java.util.function.BiConsumer<Player, ItemStack> onPickedUp = (p, i) -> { };

    /** Melee or ranged, or null for anything that is not a weapon. */
    public static Kind kindOf(ItemStack it) {
        if (it == null || it.getType().isAir()) return null;
        Material m = it.getType();
        if (m == Material.BOW || m == Material.CROSSBOW) return Kind.RANGED;
        return dev.tactical.paper.item.ItemCategory.of(m) == dev.tactical.paper.item.ItemCategory.WEAPON ? Kind.MELEE : null;
    }

    /** Drops the victim's melee and ranged weapon (one of each, the held one first) where they died. */
    public void dropFrom(Player victim) {
        Location at = victim.getLocation();
        Map<Kind, ItemStack> found = new java.util.EnumMap<>(Kind.class);
        ItemStack held = victim.getInventory().getItemInMainHand();
        Kind hk = kindOf(held);
        if (hk != null) found.put(hk, held.clone());
        for (ItemStack it : victim.getInventory().getContents()) {
            Kind k = kindOf(it);
            if (k != null && !found.containsKey(k)) found.put(k, it.clone());
        }
        int i = 0;
        for (Map.Entry<Kind, ItemStack> en : found.entrySet()) spawn(at.clone().add(i++ * 0.5, 0, 0), en.getValue(), victim.getUniqueId());
    }

    /**
     * Revive: if the weapon of {@code kind} that {@code owner} dropped when they died is still lying there, it is
     * removed (they get it back) and true is returned; false when someone took it.
     */
    public boolean reclaim(UUID owner, Kind kind) {
        for (Map.Entry<UUID, Drop> en : new ArrayList<>(drops.entrySet())) {
            Drop d = en.getValue();
            if (!owner.equals(d.owner()) || d.kind() != kind) continue;
            drops.remove(en.getKey());
            shownTo.remove(en.getKey());
            d.remove();
            return true;
        }
        return false;
    }

    private void spawn(Location at, ItemStack stack) {
        spawn(at, stack, null);
    }

    private void spawn(Location at, ItemStack stack, UUID owner) {
        ItemStack one = stack.clone();
        one.setAmount(1);
        UUID id = UUID.randomUUID();
        Item item = world.dropItem(at.clone().add(0, 0.3, 0), one, it -> {
            it.setCanPlayerPickup(false);
            it.setCanMobPickup(false);
            it.setUnlimitedLifetime(true);
            it.setVelocity(new Vector(0, 0, 0));
            it.getPersistentDataContainer().set(DROP, PersistentDataType.STRING, id.toString());
        });
        Interaction hitbox = world.spawn(item.getLocation(), Interaction.class, h -> {
            h.setInteractionWidth(0.8f);
            h.setInteractionHeight(0.6f);
            h.setResponsive(true);
            h.setPersistent(false);
            h.getPersistentDataContainer().set(DROP, PersistentDataType.STRING, id.toString());
        });
        TextDisplay tag = world.spawn(item.getLocation(), TextDisplay.class, t -> {
            t.text(Component.text().append(ChatStyle.icon(HudGlyphs.MOUSE_RIGHT))
                    .append(Component.text(" to pick up", NamedTextColor.WHITE)).build());
            t.setBillboard(Display.Billboard.CENTER);
            t.setTransformation(new org.bukkit.util.Transformation(new org.joml.Vector3f(0, 0.55f, 0),
                    new org.joml.Quaternionf(), new org.joml.Vector3f(0.6f, 0.6f, 0.6f), new org.joml.Quaternionf()));
            t.setPersistent(false);
            t.setShadowed(false);
            t.setVisibleByDefault(false); // only shown to a player looking at the drop (see tick)
            t.getPersistentDataContainer().set(DROP, PersistentDataType.STRING, id.toString());
        });
        item.addPassenger(hitbox); // they follow the item while it falls / slides
        item.addPassenger(tag);
        drops.put(hitbox.getUniqueId(), new Drop(item, hitbox, tag, owner, kindOf(one)));
    }

    /** Whether this entity is part of a weapon drop (items never merge, nothing else may use them). */
    public static boolean isDrop(Entity e) {
        return e.getPersistentDataContainer().has(DROP, PersistentDataType.STRING);
    }

    /**
     * Right-click on a drop's hitbox: the weapon goes into the slot of the player's own weapon of that kind (which is
     * dropped in its place), or a free slot if they have none. Returns false if the entity is not a drop here.
     */
    public boolean pickUp(Player p, Entity clicked) {
        Drop d = drops.remove(clicked.getUniqueId());
        if (d == null) return false;
        shownTo.remove(clicked.getUniqueId());
        if (!d.item().isValid()) {
            d.remove();
            return true;
        }
        ItemStack weapon = d.item().getItemStack();
        // carried into the next round like a kept weapon, but it was never bought: it cannot be sold back
        weapon.editMeta(m -> m.getPersistentDataContainer().set(dev.tactical.paper.shop.MatchShop.PICKED_UP,
                PersistentDataType.BYTE, (byte) 1));
        Kind kind = kindOf(weapon);
        Location at = d.item().getLocation();
        d.remove();
        PlayerInventory inv = p.getInventory();
        int slot = -1;
        for (int s = 0; s < 36; s++) {
            if (kindOf(inv.getItem(s)) == kind) {
                slot = s;
                break;
            }
        }
        if (slot >= 0) {
            ItemStack own = inv.getItem(slot);
            inv.setItem(slot, weapon);
            onPickedUp.accept(p, weapon);
            if (own != null) spawn(at, own); // swapped: yours lies where the other one was
        } else {
            int free = inv.firstEmpty();
            if (free < 0) { // no room: leave it there
                spawn(at, weapon);
                return true;
            }
            inv.setItem(free, weapon);
            onPickedUp.accept(p, weapon);
        }
        p.playSound(p.getLocation(), Sound.ITEM_ARMOR_EQUIP_GENERIC, 1f, 1.2f);
        return true;
    }

    private static final org.bukkit.plugin.Plugin PLUGIN = org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(WeaponDrops.class);
    /** Players each drop's tag is shown to right now (by interaction id). */
    private final Map<UUID, java.util.Set<UUID>> shownTo = new HashMap<>();

    /** Shows a drop's "to pick up" tag only to players looking at it from up to 6 blocks away. */
    void tick() {
        if (drops.isEmpty()) return;
        List<Player> players = world.getPlayers();
        for (Map.Entry<UUID, Drop> en : drops.entrySet()) {
            Drop d = en.getValue();
            if (!d.item().isValid() || !d.tag().isValid()) continue;
            Vector target = d.item().getLocation().toVector().add(new Vector(0, 0.3, 0));
            java.util.Set<UUID> shown = shownTo.computeIfAbsent(en.getKey(), k -> new java.util.HashSet<>());
            for (Player p : players) {
                boolean look = p.getGameMode() != org.bukkit.GameMode.SPECTATOR && looksAt(p, target);
                if (look && shown.add(p.getUniqueId())) p.showEntity(PLUGIN, d.tag());
                else if (!look && shown.remove(p.getUniqueId())) p.hideEntity(PLUGIN, d.tag());
            }
        }
    }

    /** The view ray passes within 0.5 blocks of {@code target}, in front of the eyes and at most 6 blocks away. */
    private static boolean looksAt(Player p, Vector target) {
        Location eye = p.getEyeLocation();
        Vector to = target.clone().subtract(eye.toVector());
        double along = to.dot(eye.getDirection());
        if (along <= 0 || along > 6) return false;
        double off2 = to.lengthSquared() - along * along;
        return off2 < 0.5 * 0.5;
    }

    public void clear() {
        shownTo.clear();
        for (Drop d : new ArrayList<>(drops.values())) d.remove();
        drops.clear();
        // anything left over (e.g. after a reload)
        for (Entity e : List.copyOf(world.getEntities())) if (isDrop(e)) e.remove();
    }
}
