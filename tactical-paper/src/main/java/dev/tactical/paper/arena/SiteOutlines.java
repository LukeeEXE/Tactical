package dev.tactical.paper.arena;

import dev.tactical.engine.geo.SiteOutline;
import dev.tactical.engine.map.BombSite;
import net.kyori.adventure.key.Key;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The glowing outline of every bomb site (pack model {@code tactical:site_glow}, a thin animated strip): one item
 * display per block edge of the site's footprint, standing on the floor along the edge. Shown from the start of each
 * round until the bomb is planted (then the sites are done) or the round ends.
 */
final class SiteOutlines {

    static final String MODEL = "tactical:site_glow";

    private final List<ItemDisplay> displays = new ArrayList<>();

    void show(World w, Collection<BombSite> sites) {
        hide();
        ItemStack look = new ItemStack(Material.PAPER);
        look.setData(io.papermc.paper.datacomponent.DataComponentTypes.ITEM_MODEL, Key.key(MODEL));
        for (BombSite site : sites) {
            SiteOutline o = site.outline();
            Set<Long> cols = new HashSet<>();
            for (int[] c : o.columns()) cols.add(key(c[0], c[1]));
            for (int[] c : o.columns()) {
                int x = c[0], z = c[1];
                double y = floor(w, x, z, o) + 0.01;
                // the strip lies in the plane z = -0.5 of its display (x from -0.5 to 0.5), bottom at y - 0.5
                // the model's strip lies in the plane z = +0.5 of its display (model z = 16); every strip is turned 180
                // degrees about Y (east / west ones 270), which puts it on the OUTER side of the site's edge blocks
                if (!cols.contains(key(x, z - 1))) spawn(w, look, x + 0.5, y + 0.5, z - 0.5, 180);      // north edge
                if (!cols.contains(key(x, z + 1))) spawn(w, look, x + 0.5, y + 0.5, z + 0.5, 180);      // south edge
                if (!cols.contains(key(x - 1, z))) spawn(w, look, x - 0.5, y + 0.5, z + 0.5, 270);      // west edge
                if (!cols.contains(key(x + 1, z))) spawn(w, look, x + 0.5, y + 0.5, z + 0.5, 270);      // east edge
            }
        }
    }

    void hide() {
        for (ItemDisplay d : displays) if (d.isValid()) d.remove();
        displays.clear();
    }

    private void spawn(World w, ItemStack look, double x, double y, double z, float yawDeg) {
        displays.add(w.spawn(new Location(w, x, y, z), ItemDisplay.class, d -> {
                d.setInvisible(true); // no F3+B hitbox / facing arrow (displays still render when invisible)
            d.setItemStack(look);
            d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            d.setBrightness(new Display.Brightness(15, 15));
            d.setPersistent(false);
            // full light (the model has shade off and light emission 15: the texture shows at its own brightness)
            Quaternionf rot = new Quaternionf().rotateY((float) Math.toRadians(yawDeg));
            d.setTransformation(new Transformation(new Vector3f(), rot, new Vector3f(1), new Quaternionf()));
        }));
    }

    /** The top of the floor in this column: the first solid block from a little above the outline down. */
    private static int floor(World w, int x, int z, SiteOutline o) {
        for (int y = o.maxY() + 4; y >= o.minY() - 8; y--) {
            Block b = w.getBlockAt(x, y, z);
            if (!b.isPassable()) return y + 1;
        }
        return o.minY() + 1;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }
}
