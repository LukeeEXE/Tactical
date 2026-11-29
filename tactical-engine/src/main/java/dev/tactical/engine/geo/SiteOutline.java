package dev.tactical.engine.geo;

import java.util.ArrayList;
import java.util.List;

/**
 * A bomb site's shape: an outline drawn as blocks, in order (any polygon, e.g. an L), with NO height limit. A block
 * column (x, z) is part of the site if its centre lies inside the outline or on it (the clicked outline blocks count).
 * The points' heights are only a hint for where the floor is (the site outline displays).
 */
public record SiteOutline(List<BlockPos> points) {

    /** Largest site footprint (in each direction), so iterating its columns stays bounded. */
    public static final int MAX_SPAN = 256;

    public SiteOutline {
        points = List.copyOf(points);
        if (points.size() < 3) throw new IllegalArgumentException("a site outline needs at least 3 points");
    }

    /** The old box sites: their four corners at the floor. */
    public static SiteOutline of(Region r) {
        int y = r.min().y();
        return new SiteOutline(List.of(new BlockPos(r.min().x(), y, r.min().z()), new BlockPos(r.max().x(), y, r.min().z()),
                new BlockPos(r.max().x(), y, r.max().z()), new BlockPos(r.min().x(), y, r.max().z())));
    }

    public int minX() {
        return points.stream().mapToInt(BlockPos::x).min().orElse(0);
    }

    public int maxX() {
        return points.stream().mapToInt(BlockPos::x).max().orElse(0);
    }

    public int minZ() {
        return points.stream().mapToInt(BlockPos::z).min().orElse(0);
    }

    public int maxZ() {
        return points.stream().mapToInt(BlockPos::z).max().orElse(0);
    }

    public int minY() {
        return points.stream().mapToInt(BlockPos::y).min().orElse(0);
    }

    public int maxY() {
        return points.stream().mapToInt(BlockPos::y).max().orElse(0);
    }

    public boolean tooLarge() {
        return maxX() - minX() >= MAX_SPAN || maxZ() - minZ() >= MAX_SPAN;
    }

    /** Any height: only the column matters. */
    public boolean contains(double x, double y, double z) {
        return containsColumn((int) Math.floor(x), (int) Math.floor(z));
    }

    /** Whether block column (x, z) is part of the site (inside the outline, or on it). */
    public boolean containsColumn(int x, int z) {
        if (x < minX() || x > maxX() || z < minZ() || z > maxZ()) return false;
        int n = points.size();
        boolean inside = false;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            BlockPos a = points.get(i), b = points.get(j);
            if (onSegment(a.x(), a.z(), b.x(), b.z(), x, z)) return true;
            if ((a.z() > z) != (b.z() > z)) {
                double cross = (double) (b.x() - a.x()) * (z - a.z()) / (b.z() - a.z()) + a.x();
                if (x < cross) inside = !inside;
            }
        }
        return inside;
    }

    private static boolean onSegment(int ax, int az, int bx, int bz, int px, int pz) {
        long cross = (long) (bx - ax) * (pz - az) - (long) (bz - az) * (px - ax);
        if (cross != 0) return false;
        return px >= Math.min(ax, bx) && px <= Math.max(ax, bx) && pz >= Math.min(az, bz) && pz <= Math.max(az, bz);
    }

    /** Every column of the site as {x, z}. */
    public List<int[]> columns() {
        List<int[]> out = new ArrayList<>();
        if (tooLarge()) return out;
        for (int x = minX(); x <= maxX(); x++) {
            for (int z = minZ(); z <= maxZ(); z++) if (containsColumn(x, z)) out.add(new int[]{x, z});
        }
        return out;
    }

    public int area() {
        return columns().size();
    }

    public boolean overlaps(SiteOutline o) {
        if (maxX() < o.minX() || o.maxX() < minX() || maxZ() < o.minZ() || o.maxZ() < minZ()) return false;
        for (int[] c : columns()) if (o.containsColumn(c[0], c[1])) return true;
        return false;
    }

    /** Whether every column lies inside the box's x/z range. */
    public boolean insideXZ(Region r) {
        return minX() >= r.min().x() && maxX() <= r.max().x() && minZ() >= r.min().z() && maxZ() <= r.max().z();
    }

    public double centerX() {
        return points.stream().mapToInt(BlockPos::x).average().orElse(0) + 0.5;
    }

    public double centerZ() {
        return points.stream().mapToInt(BlockPos::z).average().orElse(0) + 0.5;
    }

    @Override
    public String toString() {
        StringBuilder b = new StringBuilder();
        for (BlockPos p : points) b.append(b.length() == 0 ? "" : " -> ").append(p.x()).append(',').append(p.z());
        return b + " (" + area() + " columns)";
    }
}
