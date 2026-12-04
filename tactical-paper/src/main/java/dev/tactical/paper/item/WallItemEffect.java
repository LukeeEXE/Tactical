package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.List;
import java.util.Optional;
import java.util.function.BiPredicate;

/**
 * {@code { type: pocket_wall, width: 3, height: 3, distance: 2 }} (positive, on a shot = right-click to use): a wall of
 * construction blocks {@code width} x {@code height} appears {@code distance} blocks in front of the user, across the
 * way they look. Only air (and other passable blocks) is filled, never where a player stands; the blocks are player
 * blocks (anyone can break them, the next round removes them).
 */
public record WallItemEffect(int width, int height, double distance, Polarity polarity) implements ItemEffect {

    /** Places one construction block for the player's match (set by the arena service); false if not allowed. */
    public static volatile BiPredicate<Player, Block> placer = (p, b) -> false;

    static Optional<ItemEffect> parse(ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "width", "height", "distance", "polarity"));
        return Optional.of(new WallItemEffect(n.integer("width", 3, 1, 7), n.integer("height", 3, 1, 5),
                n.number("distance", 2, 1, 5), Polarity.POSITIVE));
    }

    @Override
    public String type() {
        return "pocket_wall";
    }

    @Override
    public int durationTicks() {
        return 0;
    }

    @Override
    public int level() {
        return 1;
    }

    @Override
    public void apply(Player target, Player source) {
        Player p = source != null ? source : target;
        int placed = 0;
        Location centre = null;
        for (Block b : cells(p)) {
            if (centre == null) centre = b.getLocation();
            if (fillable(b) && placer.test(p, b)) placed++;
        }
        if (placed > 0) p.getWorld().playSound(centre, Sound.BLOCK_STONE_PLACE, SoundCategory.PLAYERS, 1f, 0.8f);
    }

    /**
     * The blocks the wall covers for this player right now: {@code distance} blocks ahead (snapped to the nearest axis),
     * {@code width} across and {@code height} up from their feet. Empty when they look straight up or down.
     */
    List<Block> cells(Player p) {
        Location eye = p.getLocation();
        Vector look = eye.getDirection().setY(0);
        if (look.lengthSquared() < 1e-4) return List.of();
        look.normalize();
        Vector forward = Math.abs(look.getX()) > Math.abs(look.getZ()) ? new Vector(Math.signum(look.getX()), 0, 0)
                : new Vector(0, 0, Math.signum(look.getZ()));
        Vector right = new Vector(-forward.getZ(), 0, forward.getX());
        Location base = eye.clone().add(forward.clone().multiply(distance));
        int bx = base.getBlockX(), by = (int) Math.floor(eye.getY() + 0.01), bz = base.getBlockZ();
        List<Block> out = new java.util.ArrayList<>();
        for (int i = -(width / 2); i <= width / 2 - (width % 2 == 0 ? 1 : 0); i++) {
            for (int j = 0; j < height; j++) {
                out.add(p.getWorld().getBlockAt(bx + right.getBlockX() * i, by + j, bz + right.getBlockZ() * i));
            }
        }
        return out;
    }

    /** Whether the wall fills this block: empty (passable, not a cobweb) and nobody standing in it. */
    static boolean fillable(Block b) {
        return b.isPassable() && b.getType() != Material.COBWEB && !occupied(b);
    }

    /** A player (or other living entity) inside that block. */
    private static boolean occupied(Block b) {
        BoundingBox box = BoundingBox.of(b);
        for (var e : b.getWorld().getNearbyEntities(box)) if (e instanceof org.bukkit.entity.LivingEntity) return true;
        return false;
    }
}
