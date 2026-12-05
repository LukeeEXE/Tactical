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
 * {@code { type: pocket_wall, width: 5, height: 4, distance: 2, diagonal: true }} (positive, on a shot = right-click to
 * use): a wall of construction blocks {@code width} x {@code height} appears {@code distance} blocks in front of the
 * user, across the way they look. The way they look snaps to the nearest of 8 directions ({@code diagonal: false}: 4),
 * so a wall can also stand at 45 degrees; a diagonal wall is a closed staircase of blocks (no corner gaps). Only air is filled, never where a player stands; the blocks are player blocks (anyone can break
 * them, taking {@link #MINING_TIME} as long as other construction blocks; the next round removes them).
 */
public record WallItemEffect(int width, int height, double distance, boolean diagonal, Polarity polarity) implements ItemEffect {

    /** Places one construction block for the player's match (set by the arena service); false if not allowed. */
    public static volatile BiPredicate<Player, Block> placer = (p, b) -> false;

    /** Wall blocks take this much longer to mine than other construction blocks (1.25 = 25% longer). */
    public static final double MINING_TIME = 1.25;

    /** Blocks built by pocket walls (forgotten once broken or no longer a construction block). */
    private static final java.util.Set<Block> BUILT = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Whether this block was built by a pocket wall (and still stands). */
    public static boolean isWallBlock(Block b) {
        if (!BUILT.contains(b)) return false;
        if (b.getType() == Material.INFESTED_STONE) return true;
        BUILT.remove(b);
        return false;
    }

    /** The block is gone (broken, round reset). */
    public static void forget(Block b) {
        BUILT.remove(b);
    }

    static Optional<ItemEffect> parse(ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "width", "height", "distance", "diagonal", "polarity"));
        return Optional.of(new WallItemEffect(n.integer("width", 5, 1, 7), n.integer("height", 4, 1, 5),
                n.number("distance", 2, 1, 5), n.bool("diagonal", true), Polarity.POSITIVE));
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
            if (fillable(b) && placer.test(p, b)) {
                placed++;
                BUILT.add(b);
            }
        }
        if (placed > 0) p.getWorld().playSound(centre, Sound.BLOCK_STONE_PLACE, SoundCategory.PLAYERS, 1f, 0.8f);
    }

    /**
     * The blocks the wall covers for this player right now: {@code distance} blocks ahead, across the way they look
     * (snapped to the nearest of 8 directions, or 4 without {@code diagonal}), {@code width} across and {@code height}
     * up from their feet. A diagonal wall steps one block on both axes per block of width, plus one filler block per
     * step on the far side, so it is closed. Empty when they look straight up or down.
     */
    List<Block> cells(Player p) {
        Location eye = p.getLocation();
        Vector look = eye.getDirection().setY(0);
        if (look.lengthSquared() < 1e-4) return List.of();
        double yaw = Math.atan2(look.getZ(), look.getX());
        int steps = diagonal ? 8 : 4;
        double snapped = Math.round(yaw / (2 * Math.PI / steps)) * (2 * Math.PI / steps);
        int fx = (int) Math.round(Math.cos(snapped)), fz = (int) Math.round(Math.sin(snapped));
        int rx = -fz, rz = fx; // across the way they look (both non-zero on a diagonal)
        Vector ahead = new Vector(fx, 0, fz).normalize().multiply(distance);
        Location base = eye.clone().add(ahead);
        int bx = base.getBlockX(), by = (int) Math.floor(eye.getY() + 0.01), bz = base.getBlockZ();
        boolean diag = fx != 0 && fz != 0;
        // the filler between two diagonal steps: the corner block further from the player
        int cx = rx * fx > 0 ? rx : 0, cz = cx == 0 ? rz : 0;
        List<Block> out = new java.util.ArrayList<>();
        int from = -(width / 2), to = width / 2 - (width % 2 == 0 ? 1 : 0);
        for (int i = from; i <= to; i++) {
            for (int j = 0; j < height; j++) {
                out.add(p.getWorld().getBlockAt(bx + rx * i, by + j, bz + rz * i));
                if (diag && i < to) out.add(p.getWorld().getBlockAt(bx + rx * i + cx, by + j, bz + rz * i + cz));
            }
        }
        return out;
    }

    /** Whether the wall fills this block: air only (never grass, cobwebs, carpets...) and nobody standing in it. */
    static boolean fillable(Block b) {
        return b.getType().isAir() && !occupied(b);
    }

    /** A player (or other living entity) inside that block. */
    private static boolean occupied(Block b) {
        BoundingBox box = BoundingBox.of(b);
        for (var e : b.getWorld().getNearbyEntities(box)) if (e instanceof org.bukkit.entity.LivingEntity) return true;
        return false;
    }
}
