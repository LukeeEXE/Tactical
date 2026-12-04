package dev.tactical.paper.item;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * While a player holds a Pocket Wall (an item with a {@code pocket_wall} effect) in their main hand, they see where
 * the wall will go: one see-through block per wall block (light blue where it will be built, red where something is in
 * the way). Only they see it; it follows where they look.
 */
final class WallPreview {

    private static final BlockData FREE = Material.LIGHT_BLUE_STAINED_GLASS.createBlockData();
    private static final BlockData BLOCKED = Material.RED_STAINED_GLASS.createBlockData();
    /** Slightly smaller than a block, centred: no flickering against neighbouring blocks. */
    private static final Transformation SHAPE = new Transformation(new Vector3f(0.02f, 0.02f, 0.02f), new AxisAngle4f(),
            new Vector3f(0.96f, 0.96f, 0.96f), new AxisAngle4f());

    private final Plugin plugin;
    private final ItemService items;
    private final Map<UUID, List<BlockDisplay>> shown = new HashMap<>();

    WallPreview(Plugin plugin, ItemService items) {
        this.plugin = plugin;
        this.items = items;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 2L, 2L);
    }

    private WallItemEffect wallOf(Player p) {
        ItemDefinition d = items.definitionOf(p.getInventory().getItemInMainHand()).orElse(null);
        if (d == null) return null;
        for (ItemEffect e : d.effects()) if (e instanceof WallItemEffect w) return w;
        return null;
    }

    private void tick() {
        for (UUID id : List.copyOf(shown.keySet())) {
            Player p = Bukkit.getPlayer(id);
            if (p == null || wallOf(p) == null) clear(id);
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            WallItemEffect w = wallOf(p);
            if (w == null || p.getGameMode() == org.bukkit.GameMode.SPECTATOR) continue;
            List<Block> cells = w.cells(p);
            List<BlockDisplay> ds = shown.computeIfAbsent(p.getUniqueId(), k -> new ArrayList<>());
            while (ds.size() > cells.size()) ds.removeLast().remove();
            for (int i = 0; i < cells.size(); i++) {
                Block b = cells.get(i);
                BlockData look = WallItemEffect.fillable(b) ? FREE : BLOCKED;
                if (i >= ds.size() || !ds.get(i).isValid() || !ds.get(i).getWorld().equals(b.getWorld())) {
                    BlockDisplay d = b.getWorld().spawn(b.getLocation(), BlockDisplay.class, e -> {
                        e.setBlock(look);
                        e.setTransformation(SHAPE);
                        e.setPersistent(false);
                        e.setVisibleByDefault(false);
                        e.setTeleportDuration(2); // glides along as they turn
                        e.setBrightness(new org.bukkit.entity.Display.Brightness(15, 15));
                    });
                    p.showEntity(plugin, d);
                    if (i < ds.size()) ds.set(i, d);
                    else ds.add(d);
                    continue;
                }
                BlockDisplay d = ds.get(i);
                if (!d.getBlock().equals(look)) d.setBlock(look);
                if (!d.getLocation().toBlockLocation().equals(b.getLocation())) d.teleport(b.getLocation());
            }
        }
    }

    private void clear(UUID id) {
        List<BlockDisplay> ds = shown.remove(id);
        if (ds != null) for (BlockDisplay d : ds) if (d.isValid()) d.remove();
    }

    void shutdown() {
        for (UUID id : List.copyOf(shown.keySet())) clear(id);
    }
}
