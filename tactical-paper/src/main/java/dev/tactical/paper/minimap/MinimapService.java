package dev.tactical.paper.minimap;

import dev.tactical.engine.geo.BlockPos;
import dev.tactical.engine.geo.Region;
import dev.tactical.engine.geo.SpawnPoint;
import dev.tactical.engine.map.BombSite;
import dev.tactical.engine.map.MapDefinition;
import dev.tactical.engine.minimap.MinimapRenderer;
import dev.tactical.engine.pack.PackBuilder;
import dev.tactical.engine.team.Side;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.arena.ArenaService;
import dev.tactical.paper.arena.MatchArena;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.hud.TextOffsets;
import dev.tactical.paper.map.MapService;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.pack.PackService;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The minimap. Every map gets an outline-style layout, generated from its template world (the walkable floor that
 * can be reached from the spawns, see {@link MinimapRenderer}) into {@code resourcepack/minimap/generated/<map>.png},
 * redone whenever the map changes. A hand-drawn {@code resourcepack/minimap/<map>.png} (north up, covering the map's
 * bounds exactly) is used instead when present. In a match each player sees it top-left (moved there by the pack's
 * text shader) with everyone it may see as a small player head on a plate (yellow: you; team colour: teammates and
 * revealed opponents), the team's Q pings, and the bomb (planted: for everyone; dropped: for the attackers).
 */
public final class MinimapService implements Service {

    /** A map's minimap glyph and how world positions map onto it. */
    record Entry(char glyph, int width, int height, int originX, int originZ, double scale, int pad) {
        int px(double x) {
            return (int) Math.floor((x - originX) * scale) + pad;
        }

        int py(double z) {
            return (int) Math.floor((z - originZ) * scale) + pad;
        }
    }

    /** Longest side of a generated minimap, in pixels (GUI pixels on screen). */
    static final int MAX_SIZE = 84;
    private static final Key FONT = Key.key("tactical", "minimap");
    private static final char FIRST_MAP_GLYPH = '';
    private static final int COLUMNS_PER_TICK = 600;

    private final Plugin plugin;
    private final MapService maps;
    private final PackService pack;
    private final ArenaService arenas;
    private final Logger log;
    private volatile Map<String, Entry> entries = Map.of();
    private boolean generating;

    public MinimapService(Plugin plugin, MapService maps, PackService pack, ArenaService arenas, Logger log) {
        this.plugin = plugin;
        this.maps = maps;
        this.pack = pack;
        this.arenas = arenas;
        this.log = log;
    }

    @Override
    public void enable() {
        PackService.minimaps = this::assets;
        dev.tactical.paper.hud.MatchHud.minimap = this::line;
        Bukkit.getScheduler().runTaskLater(plugin, () -> refresh(null, false), 60L);
    }

    @Override
    public void disable() {
        PackService.minimaps = Map::of;
        dev.tactical.paper.hud.MatchHud.minimap = (m, id) -> Component.empty();
    }

    private Path dir() {
        return pack.sourceRoot().resolve("minimap");
    }

    // ------------------------------------------------------------------ images for the pack

    /** Every map's minimap (hand-drawn first, else generated), with stable glyphs (maps sorted by id). Main thread. */
    public Map<String, PackBuilder.Minimap> assets() {
        Map<String, PackBuilder.Minimap> out = new LinkedHashMap<>();
        Map<String, Entry> next = new LinkedHashMap<>();
        char glyph = FIRST_MAP_GLYPH;
        for (MapDefinition def : new TreeMap<>(maps.maps()).values()) {
            if (def.bounds() == null) continue;
            try {
                Path custom = dir().resolve(def.id() + ".png"), gen = dir().resolve("generated").resolve(def.id() + ".png");
                Entry e;
                byte[] png;
                if (Files.exists(custom)) {
                    png = Files.readAllBytes(custom);
                    BufferedImage img = ImageIO.read(custom.toFile());
                    int bw = def.bounds().max().x() - def.bounds().min().x() + 1;
                    e = new Entry(glyph, img.getWidth(), img.getHeight(), def.bounds().min().x(), def.bounds().min().z(),
                            img.getWidth() / (double) bw, 0);
                } else if (Files.exists(gen)) {
                    png = Files.readAllBytes(gen);
                    BufferedImage img = ImageIO.read(gen.toFile());
                    Properties meta = meta(def.id());
                    e = new Entry(glyph, img.getWidth(), img.getHeight(), Integer.parseInt(meta.getProperty("originX")),
                            Integer.parseInt(meta.getProperty("originZ")), Double.parseDouble(meta.getProperty("scale")),
                            Integer.parseInt(meta.getProperty("pad")));
                } else {
                    continue;
                }
                out.put(def.id(), new PackBuilder.Minimap(glyph, png));
                next.put(def.id(), e);
                glyph++;
            } catch (IOException | RuntimeException ex) {
                log.log(Level.WARNING, "[minimap] could not read the minimap of " + def.id(), ex);
            }
        }
        entries = Map.copyOf(next);
        return out;
    }

    private Properties meta(String mapId) throws IOException {
        Properties p = new Properties();
        Path f = dir().resolve("generated").resolve(mapId + ".properties");
        if (Files.exists(f)) try (var in = Files.newInputStream(f)) {
            p.load(in);
        }
        return p;
    }

    // ------------------------------------------------------------------ generation

    /**
     * Generates the minimaps that are missing or out of date ({@code only} one map, or all; {@code force}: even if
     * up to date), one map after the other a few hundred block columns per tick, then rebuilds the pack.
     */
    private boolean startupDone;

    public void refresh(String only, boolean force) {
        if (generating) return;
        boolean startup = !startupDone;
        startupDone = true;
        Deque<MapDefinition> todo = new ArrayDeque<>();
        for (MapDefinition def : new TreeMap<>(maps.maps()).values()) {
            if (def.bounds() == null || (only != null && !only.equals(def.id()))) continue;
            if (Files.exists(dir().resolve(def.id() + ".png"))) continue; // hand-drawn
            if (!maps.worlds().templateExists(def.id())) continue;
            try {
                String at = meta(def.id()).getProperty("updatedAt");
                if (!force && at != null && Long.parseLong(at) == def.updatedAt() && Files.exists(dir().resolve("generated").resolve(def.id() + ".png"))) continue;
            } catch (IOException | NumberFormatException ignored) {
                // regenerate
            }
            todo.add(def);
        }
        if (todo.isEmpty()) {
            if (startup) pack.rebuild(); // the first build ran before the minimaps were known
            return;
        }
        generating = true;
        next(todo, 0);
    }

    private void next(Deque<MapDefinition> todo, int done) {
        MapDefinition def = todo.poll();
        if (def == null) {
            generating = false;
            log.info("[minimap] generated " + done + " minimap(s); rebuilding the pack");
            pack.rebuild();
            return;
        }
        World w;
        try {
            w = maps.worlds().loadTemplate(def.id());
        } catch (RuntimeException ex) {
            log.log(Level.WARNING, "[minimap] cannot load the template of " + def.id(), ex);
            next(todo, done);
            return;
        }
        new Sampler(def, w, () -> next(todo, done + 1)).runTaskTimer(plugin, 1L, 1L);
    }

    /** Walks the map's columns over several ticks, then floods the floor from the spawns and draws it. */
    private final class Sampler extends BukkitRunnable {
        private final MapDefinition def;
        private final World world;
        private final Runnable then;
        private final int minX, minY, minZ, maxY, width, depth;
        private final int[][] stands; // per column: the y of every block a player can stand on
        private int column;

        Sampler(MapDefinition def, World world, Runnable then) {
            this.def = def;
            this.world = world;
            this.then = then;
            Region b = def.bounds();
            minX = b.min().x();
            minY = b.min().y();
            minZ = b.min().z();
            maxY = b.max().y();
            width = b.max().x() - minX + 1;
            depth = b.max().z() - minZ + 1;
            stands = new int[width * depth][];
        }

        @Override
        public void run() {
            int end = Math.min(stands.length, column + COLUMNS_PER_TICK);
            for (; column < end; column++) stands[column] = scan(minX + column % width, minZ + column / width);
            if (column < stands.length) return;
            cancel();
            try {
                finish();
            } catch (RuntimeException | IOException ex) {
                log.log(Level.WARNING, "[minimap] generating " + def.id() + " failed", ex);
            }
            then.run();
        }

        private int[] scan(int x, int z) {
            List<Integer> ys = new ArrayList<>();
            for (int y = maxY; y >= minY; y--) {
                if (floorBlock(world.getBlockAt(x, y, z)) && open(world.getBlockAt(x, y + 1, z)) && open(world.getBlockAt(x, y + 2, z))) {
                    ys.add(y);
                }
            }
            int[] out = new int[ys.size()];
            for (int i = 0; i < out.length; i++) out[i] = ys.get(i);
            return out;
        }

        private void finish() throws IOException {
            // flood the floor from the spawns: steps up of 1 block (only with room to jump: 3 open blocks above), drops of
            // up to 4. Roofs and ceilings are never reached this way (their tops are 4+ blocks above the floor under
            // them), so they never show.
            Set<Long> seen = new HashSet<>();
            Deque<long[]> queue = new ArrayDeque<>();
            List<SpawnPoint> starts = new ArrayList<>(def.attackerSpawns());
            starts.addAll(def.defenderSpawns());
            if (def.bombSpawn() != null) starts.add(def.bombSpawn());
            for (SpawnPoint s : starts) {
                int cx = (int) Math.floor(s.x()) - minX, cz = (int) Math.floor(s.z()) - minZ;
                if (cx < 0 || cz < 0 || cx >= width || cz >= depth) continue;
                int best = Integer.MIN_VALUE;
                for (int y : stands[cz * width + cx]) if (y <= Math.floor(s.y()) && y > best) best = y;
                if (best != Integer.MIN_VALUE) visit(seen, queue, cz * width + cx, best);
            }
            boolean anyStart = !queue.isEmpty();
            while (!queue.isEmpty()) {
                long[] n = queue.poll();
                int col = (int) n[0], y = (int) n[1], x = col % width, z = col / width;
                int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                for (int[] d : dirs) {
                    int nx = x + d[0], nz = z + d[1];
                    if (nx < 0 || nz < 0 || nx >= width || nz >= depth) continue;
                    int nc = nz * width + nx;
                    for (int ny : stands[nc]) {
                        if (ny - y > 1 || y - ny > 4) continue;
                        if (ny - y == 1 && !open(world.getBlockAt(minX + x, y + 3, minZ + z))) continue; // no room to jump
                        visit(seen, queue, nc, ny);
                    }
                }
            }
            boolean[] floor = new boolean[width * depth];
            char[] site = new char[width * depth];
            for (int col = 0; col < stands.length; col++) {
                int[] ys = stands[col];
                for (int k = 0; k < ys.length; k++) {
                    int y = ys[k];
                    // reachable from the spawns; without spawns yet, only the lowest floor of each column (never a roof)
                    if (anyStart ? !seen.contains(key(col, y)) : k != ys.length - 1) continue;
                    floor[col] = true;
                    double wx = minX + col % width + 0.5, wz = minZ + col / width + 0.5;
                    for (BombSite s : def.sites().values()) {
                        if (s.outline() != null && s.outline().contains(wx, y + 1, wz)) {
                            site[col] = Character.toUpperCase(s.id().isEmpty() ? 'A' : s.id().charAt(0));
                        }
                    }
                }
            }
            MinimapRenderer.Result r = MinimapRenderer.render(new MinimapRenderer.Grid(minX, minZ, width, depth, floor, site), MAX_SIZE,
                    letterFont());
            Path gen = dir().resolve("generated");
            Files.createDirectories(gen);
            ImageIO.write(r.image(), "png", gen.resolve(def.id() + ".png").toFile());
            Properties p = new Properties();
            p.setProperty("originX", String.valueOf(r.originX()));
            p.setProperty("originZ", String.valueOf(r.originZ()));
            p.setProperty("scale", String.valueOf(r.scale()));
            p.setProperty("pad", String.valueOf(r.pad()));
            p.setProperty("updatedAt", String.valueOf(def.updatedAt()));
            try (var out = Files.newOutputStream(gen.resolve(def.id() + ".properties"))) {
                p.store(out, "Tactical minimap of " + def.id() + " (generated; draw minimap/" + def.id() + ".png to replace it)");
            }
            log.info("[minimap] " + def.id() + ": " + r.image().getWidth() + "x" + r.image().getHeight() + " px");
        }

        private long key(int col, int y) {
            return ((long) col << 12) | (y + 2048);
        }

        private void visit(Set<Long> seen, Deque<long[]> queue, int col, int y) {
            if (seen.add(key(col, y))) queue.add(new long[]{col, y});
        }
    }

    /** Pinch (resourcepack/fonts/pinch.ttf) at its native 7 px, for the site letters; null: the built-in letters. */
    private java.awt.Font letterFont() {
        Path ttf = pack.sourceRoot().resolve("fonts").resolve("pinch.ttf");
        if (!Files.exists(ttf)) return null;
        try {
            return java.awt.Font.createFont(java.awt.Font.TRUETYPE_FONT, ttf.toFile()).deriveFont(7f);
        } catch (Exception ex) {
            log.log(Level.WARNING, "[minimap] cannot read " + ttf + ": built-in letters", ex);
            return null;
        }
    }

    /** Solid ground a player stands on (map-editing blocks such as barriers are walls, not floor). */
    private static boolean floorBlock(Block b) {
        Material m = b.getType();
        return m.isSolid() && m != Material.BARRIER && m != Material.STRUCTURE_VOID && !b.isPassable();
    }

    /** Room for a player: passable and not a barrier. */
    private static boolean open(Block b) {
        Material m = b.getType();
        return b.isPassable() && m != Material.BARRIER && m != Material.STRUCTURE_VOID && m != Material.LAVA;
    }

    /** /minimap regen [map]: draws the layouts again (after editing a map). */
    public com.mojang.brigadier.tree.LiteralCommandNode<io.papermc.paper.command.brigadier.CommandSourceStack> command() {
        return io.papermc.paper.command.brigadier.Commands.literal("minimap")
                .requires(s -> s.getSender().hasPermission("tactical.admin.maps"))
                .then(io.papermc.paper.command.brigadier.Commands.literal("regen")
                        .executes(ctx -> {
                            if (generating) {
                                ctx.getSource().getSender().sendMessage(Component.text("Already generating minimaps."));
                                return 0;
                            }
                            ctx.getSource().getSender().sendMessage(Component.text("Generating every map's minimap..."));
                            refresh(null, true);
                            return 1;
                        })
                        .then(io.papermc.paper.command.brigadier.Commands.argument("map", com.mojang.brigadier.arguments.StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    for (String id : maps.maps().keySet()) if (id.startsWith(b.getRemainingLowerCase())) b.suggest(id);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> {
                                    String id = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "map");
                                    ctx.getSource().getSender().sendMessage(Component.text("Generating the minimap of " + id + "..."));
                                    refresh(id, true);
                                    return 1;
                                })))
                .build();
    }

    // ------------------------------------------------------------------ the live minimap line

    /** The minimap line of the boss bar HUD for one player: the map and its dots (no width: the shader places it). */
    Component line(GameMatch match, UUID viewer) {
        MatchArena arena = arenas.arena(match.id()).orElse(null);
        if (arena == null) return Component.empty();
        Entry e = entries.get(arena.map().id());
        MatchMember me = match.member(viewer).orElse(null);
        if (e == null || me == null) return Component.empty();
        TextComponent.Builder b = Component.text();
        glyph(b, e.glyph(), e.width(), 15, 0, 0);
        World world = arena.world();
        // the bomb: planted (everyone), dropped (attackers)
        arena.bomb().planted().ifPresent(l -> dot(b, e, PackBuilder.MINIMAP_BOMB, PackBuilder.MINIMAP_BOMB_W, 3, l));
        if (match.flow().sideOf(me.team()) == Side.ATTACKERS) {
            arena.bomb().droppedAt().ifPresent(l -> dot(b, e, PackBuilder.MINIMAP_BOMB, PackBuilder.MINIMAP_BOMB_W, 3, l));
        }
        // the team's Q pings
        for (Location l : dev.tactical.paper.hud.PingService.pings(match, me.team())) {
            if (l.getWorld().equals(world)) dot(b, e, PackBuilder.MINIMAP_PING, PackBuilder.MINIMAP_PING_W, 0, l);
        }
        Player self = null;
        for (MatchMember mm : match.members()) {
            if (mm.virtual()) continue;
            Player p = Bukkit.getPlayer(mm.uuid());
            if (p == null || !p.getWorld().equals(world)) continue;
            if (!match.flow().participant(mm.uuid()).map(dev.tactical.engine.match.Participant::active).orElse(false)) continue;
            int color = mm.team() == TeamId.A ? 1 : 2;
            if (mm.uuid().equals(viewer)) {
                self = p;
            } else if (mm.team() == me.team()
                    || dev.tactical.paper.item.TimedEffects.reveals(viewer, mm.uuid()) || p.hasPotionEffect(PotionEffectType.GLOWING)) {
                head(b, e, p, color);
            }
        }
        if (self != null) head(b, e, self, 0); // you, on top, on a yellow plate
        return b.build().shadowColor(ShadowColor.none());
    }

    /**
     * The player's head, drawn 5 px (an 8 px inline head shrunk by the pack's text shader: colour index 14) on a 7 px
     * plate in {@code color}, centred on the player; the head itself is not tinted.
     */
    private static void head(TextComponent.Builder b, Entry e, Player p, int color) {
        int cx = e.px(p.getLocation().getX()), cy = e.py(p.getLocation().getZ());
        int half = PackBuilder.MINIMAP_PLATE_W / 2;
        if (cx < -half || cy < -half || cx > e.width() + half || cy > e.height() + half) return; // off the map
        int px = Math.max(0, cx - half), py = Math.max(0, Math.min(255, cy - half));
        glyph(b, PackBuilder.MINIMAP_PLATE, PackBuilder.MINIMAP_PLATE_W, color, px, py);
        int hx = px + 1, hy = Math.min(255, py + 2); // inline heads sit 1 px higher than glyphs (rows -1..6)
        b.append(TextOffsets.space(hx));
        b.append(dev.tactical.paper.hud.Heads.text(p.getUniqueId(), p.getName()).color(TextColor.color((14 << 4) | 5, 0xBB, hy)));
        b.append(TextOffsets.space(-hx - HEAD_ADVANCE));
    }

    /** Width the game gives an inline player head (hud.yml head-advance). */
    private static final int HEAD_ADVANCE = 8;

    private static void dot(TextComponent.Builder b, Entry e, char glyph, int w, int color, Location at) {
        int x = e.px(at.getX()) - w / 2, y = e.py(at.getZ()) - w / 2;
        if (x < -w || y < -w || x > e.width() || y > e.height()) return; // off the map
        glyph(b, glyph, w, color, Math.max(0, x), Math.max(0, Math.min(255, y)));
    }

    /** One glyph at (dx, dy) on the minimap, with no width of its own: the marker colour tells the shader where. */
    private static void glyph(TextComponent.Builder b, char glyph, int w, int color, int dx, int dy) {
        if (dx != 0) b.append(TextOffsets.space(dx));
        b.append(Component.text(String.valueOf(glyph)).font(FONT).color(TextColor.color((color << 4) | 5, 0xBB, dy)));
        b.append(TextOffsets.space(-dx - (w + 1)));
    }
}
