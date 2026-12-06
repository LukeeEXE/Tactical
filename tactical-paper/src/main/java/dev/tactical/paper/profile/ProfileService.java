package dev.tactical.paper.profile;

import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.storage.Database;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Player profiles ({@code profile/profile.yml}, database tables {@code profiles}, {@code owned_titles},
 * {@code weapon_skins}):
 * <ul>
 *   <li><b>Rank</b>: a small icon for a player's status (staff...). Set with {@code /rank set}, or given by a
 *       permission ({@code ranks.<id>.permission}).</li>
 *   <li><b>Title</b>: a collectable. Equipped, it shows as a small icon before the name (chat, name tags) or as its
 *       badge (profile), and colours the player's name. Titles with {@code everyone: true} are owned by all.</li>
 *   <li>Region (with ping), linked Discord account, level, equipped weapon skins and hat.</li>
 * </ul>
 * Chat reads {@code <rank><title><name>: <message>}.
 */
public final class ProfileService implements Service, Listener {

    /** A title: its art ({@code icon} = a bundled title id), name colour, and whether every player owns it. */
    public record Title(String id, String name, char glyph, String badgeModel, String iconModel, TextColor nameColor, boolean everyone) {
    }

    public record Rank(String id, String name, char glyph, String iconModel, String permission) {
    }

    public record Region(String id, String name) {
    }

    /** One player's profile (cached while online, loaded on demand for profiles of offline players). */
    public static final class Profile {
        public final UUID id;
        public volatile String name = "?";
        public volatile String rank, title, region, discordId, discordName, hat;
        public volatile int level = 1;
        public final Set<String> titles = ConcurrentHashMap.newKeySet();
        public final Map<String, String> skins = new ConcurrentHashMap<>();

        Profile(UUID id) {
            this.id = id;
        }
    }

    private static final Map<String, Character> TITLE_GLYPHS = Map.of("beta", HudGlyphs.TITLE_BETA, "festive", HudGlyphs.TITLE_FESTIVE);
    private static final Map<String, Character> RANK_GLYPHS = Map.of("staff", HudGlyphs.RANK_STAFF);

    private static volatile ProfileService instance;

    private final Plugin plugin;
    private final Path root;
    private final Database db;
    private final Logger log;
    private final Map<UUID, Profile> online = new ConcurrentHashMap<>();
    private volatile Map<String, Title> titles = Map.of();
    private volatile Map<String, Rank> ranks = Map.of();
    private volatile Map<String, Region> regions = Map.of();
    private volatile YamlConfiguration settings = new YamlConfiguration();

    public ProfileService(Plugin plugin, Path root, Database db, Logger log) {
        this.plugin = plugin;
        this.root = root;
        this.db = db;
        this.log = log;
    }

    public static Optional<ProfileService> get() {
        return Optional.ofNullable(instance);
    }

    @Override
    public void enable() throws Exception {
        instance = this;
        reload();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (Player p : Bukkit.getOnlinePlayers()) onJoin(p);
        dev.tactical.paper.social.PlayerTitles.setProvider(this::icons);
        dev.tactical.paper.hud.NametagService.lobbyLines = p -> {
            Profile pr = online.get(p.getUniqueId());
            return new Component[]{displayName(p.getUniqueId(), p.getName()),
                    Component.text("Level " + (pr == null ? 1 : Math.max(1, pr.level)), NamedTextColor.GRAY)};
        };
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
        dev.tactical.paper.social.PlayerTitles.setProvider(null);
        dev.tactical.paper.hud.NametagService.lobbyLines = p -> null;
        instance = null;
    }

    public synchronized void reload() throws java.io.IOException {
        Path file = root.resolve("profile/profile.yml");
        if (!Files.exists(file)) {
            Files.createDirectories(file.getParent());
            try (var in = ProfileService.class.getClassLoader().getResourceAsStream("defaults/profile/profile.yml")) {
                if (in != null) Files.write(file, in.readAllBytes());
            }
        }
        YamlConfiguration c = YamlConfiguration.loadConfiguration(file.toFile());
        Map<String, Title> t = new LinkedHashMap<>();
        ConfigurationSection ts = c.getConfigurationSection("titles");
        if (ts != null) for (String id : ts.getKeys(false)) {
            ConfigurationSection s = ts.getConfigurationSection(id);
            if (s == null) continue;
            String art = s.getString("icon", id);
            Character g = TITLE_GLYPHS.get(art);
            if (g == null) {
                log.warning("[profile] title '" + id + "': no bundled art '" + art + "' (have: " + TITLE_GLYPHS.keySet() + ")");
                continue;
            }
            TextColor color = TextColor.fromHexString(s.getString("name-color", "#FFFFFF"));
            t.put(id, new Title(id, s.getString("name", id), g, "tactical:profile_title_" + art, "tactical:title_icon_" + art,
                    color == null ? NamedTextColor.WHITE : color, s.getBoolean("everyone", false)));
        }
        Map<String, Rank> r = new LinkedHashMap<>();
        ConfigurationSection rs = c.getConfigurationSection("ranks");
        if (rs != null) for (String id : rs.getKeys(false)) {
            ConfigurationSection s = rs.getConfigurationSection(id);
            if (s == null) continue;
            String art = s.getString("icon", id);
            Character g = RANK_GLYPHS.get(art);
            if (g == null) {
                log.warning("[profile] rank '" + id + "': no bundled art '" + art + "' (have: " + RANK_GLYPHS.keySet() + ")");
                continue;
            }
            r.put(id, new Rank(id, s.getString("name", id), g, "tactical:rank_icon_" + art, s.getString("permission", null)));
        }
        Map<String, Region> reg = new LinkedHashMap<>();
        ConfigurationSection gs = c.getConfigurationSection("regions");
        if (gs != null) for (String id : gs.getKeys(false)) reg.put(id, new Region(id, gs.getString(id, id)));
        titles = Map.copyOf(t);
        ranks = Map.copyOf(r);
        regions = java.util.Collections.unmodifiableMap(reg);
        settings = c;
        log.info("[profile] " + t.size() + " titles, " + r.size() + " ranks, " + reg.size() + " regions");
    }

    public YamlConfiguration settings() {
        return settings;
    }

    public Map<String, Title> titles() {
        return titles;
    }

    public Map<String, Rank> ranks() {
        return ranks;
    }

    public Map<String, Region> regions() {
        return regions;
    }

    // ------------------------------------------------------------------ loading

    @EventHandler(priority = EventPriority.LOW)
    public void onJoin(PlayerJoinEvent e) {
        onJoin(e.getPlayer());
    }

    private void onJoin(Player p) {
        Profile pr = new Profile(p.getUniqueId());
        pr.name = p.getName();
        online.put(p.getUniqueId(), pr);
        load(p.getUniqueId(), pr);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        online.remove(e.getPlayer().getUniqueId());
    }

    /** The cached profile of an online player (empty until it has loaded, which is quick). */
    public Optional<Profile> cached(UUID id) {
        return Optional.ofNullable(online.get(id));
    }

    /** Any player's profile: cached when online, otherwise read from the database. */
    public CompletableFuture<Profile> profile(UUID id) {
        Profile p = online.get(id);
        if (p != null) return CompletableFuture.completedFuture(p);
        return load(id, new Profile(id));
    }

    private CompletableFuture<Profile> load(UUID id, Profile pr) {
        return db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT rank, title, region, discord_id, discord_name, hat FROM profiles WHERE uuid = ?")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        pr.rank = rs.getString(1);
                        pr.title = rs.getString(2);
                        pr.region = rs.getString(3);
                        pr.discordId = rs.getString(4);
                        pr.discordName = rs.getString(5);
                        pr.hat = rs.getString(6);
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT title FROM owned_titles WHERE uuid = ?")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) pr.titles.add(rs.getString(1));
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT weapon, skin FROM weapon_skins WHERE uuid = ?")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) pr.skins.put(rs.getString(1), rs.getString(2));
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT last_name, level FROM players WHERE uuid = ?")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        if (pr.name.equals("?")) pr.name = rs.getString(1);
                        pr.level = Math.max(1, rs.getInt(2));
                    }
                }
            }
            return pr;
        });
    }

    /** Writes one column of the player's profile row. */
    private CompletableFuture<Integer> saveColumn(UUID id, String column, String value) {
        return db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO profiles (uuid, " + column + ") VALUES (?, ?) "
                    + "ON CONFLICT(uuid) DO UPDATE SET " + column + " = excluded." + column)) {
                ps.setString(1, id.toString());
                ps.setString(2, value);
                return ps.executeUpdate();
            }
        });
    }

    // ------------------------------------------------------------------ titles and ranks

    /** Titles the player owns: granted ones plus those everyone has. */
    public List<Title> ownedTitles(UUID id) {
        Profile p = online.get(id);
        List<Title> out = new ArrayList<>();
        for (Title t : titles.values()) if (t.everyone() || (p != null && p.titles.contains(t.id()))) out.add(t);
        return out;
    }

    public List<Title> ownedTitles(Profile p) {
        List<Title> out = new ArrayList<>();
        for (Title t : titles.values()) if (t.everyone() || p.titles.contains(t.id())) out.add(t);
        return out;
    }

    /** The equipped title, if it still exists and is still owned. */
    public Optional<Title> title(Profile p) {
        if (p == null || p.title == null) return Optional.empty();
        Title t = titles.get(p.title);
        return t != null && (t.everyone() || p.titles.contains(t.id())) ? Optional.of(t) : Optional.empty();
    }

    public Optional<Title> title(UUID id) {
        return title(online.get(id));
    }

    /** The rank: set explicitly, else the first rank whose permission the (online) player has. */
    public Optional<Rank> rank(UUID id) {
        Profile p = online.get(id);
        if (p != null && p.rank != null && ranks.containsKey(p.rank)) return Optional.of(ranks.get(p.rank));
        Player pl = Bukkit.getPlayer(id);
        if (pl != null) for (Rank r : ranks.values()) if (r.permission() != null && pl.hasPermission(r.permission())) return Optional.of(r);
        return Optional.empty();
    }

    public Optional<Rank> rank(Profile p) {
        if (p.rank != null && ranks.containsKey(p.rank)) return Optional.of(ranks.get(p.rank));
        return rank(p.id);
    }

    /** "[rank icon][title icon] " before a name (chat font icons), or empty. */
    public Component prefix(UUID id) {
        Component icons = icons(id);
        return icons.equals(Component.empty()) ? icons : Component.text().append(icons).append(Component.space()).build();
    }

    /** "[rank icon][title icon]" (no trailing space), or empty. */
    public Component icons(UUID id) {
        net.kyori.adventure.text.TextComponent.Builder b = Component.text();
        boolean any = false;
        Optional<Rank> r = rank(id);
        if (r.isPresent()) {
            b.append(ChatStyle.icon(r.get().glyph()));
            any = true;
        }
        Optional<Title> t = title(id);
        if (t.isPresent()) {
            if (any) b.append(dev.tactical.paper.hud.TextOffsets.space(1));
            b.append(ChatStyle.icon(t.get().glyph()));
            any = true;
        }
        return any ? b.build() : Component.empty();
    }

    /** The colour of the player's name: their title's, else white. */
    public TextColor nameColor(UUID id) {
        return title(id).map(Title::nameColor).orElse(NamedTextColor.WHITE);
    }

    /** {@code <rank><title><name>} with the name in the title's colour. */
    public Component displayName(UUID id, String name) {
        return Component.text().append(prefix(id)).append(Component.text(name, nameColor(id))).build();
    }

    public void equipTitle(Player p, String titleId) {
        Profile pr = online.get(p.getUniqueId());
        if (pr == null) return;
        if (titleId != null) {
            Title t = titles.get(titleId);
            if (t == null || !(t.everyone() || pr.titles.contains(titleId))) {
                p.sendMessage(Component.text("You do not own that title.", NamedTextColor.RED));
                return;
            }
        }
        pr.title = titleId;
        saveColumn(p.getUniqueId(), "title", titleId);
    }

    public CompletableFuture<Boolean> grantTitle(UUID id, String titleId, boolean grant) {
        Profile pr = online.get(id);
        if (pr != null) {
            if (grant) pr.titles.add(titleId);
            else {
                pr.titles.remove(titleId);
                if (titleId.equals(pr.title)) pr.title = null;
            }
        }
        long now = System.currentTimeMillis();
        return db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement(grant
                    ? "INSERT OR IGNORE INTO owned_titles (uuid, title, granted_at) VALUES (?, ?, ?)"
                    : "DELETE FROM owned_titles WHERE uuid = ? AND title = ?")) {
                ps.setString(1, id.toString());
                ps.setString(2, titleId);
                if (grant) ps.setLong(3, now);
                return ps.executeUpdate() > 0;
            }
        });
    }

    public CompletableFuture<Integer> setRank(UUID id, String rankId) {
        Profile pr = online.get(id);
        if (pr != null) pr.rank = rankId;
        return saveColumn(id, "rank", rankId);
    }

    public void setRegion(Player p, String regionId) {
        Profile pr = online.get(p.getUniqueId());
        if (pr != null) pr.region = regionId;
        saveColumn(p.getUniqueId(), "region", regionId);
    }

    /** Saves a linked Discord account (null id: unlinked). */
    public CompletableFuture<Integer> setDiscord(UUID id, String discordId, String discordName) {
        Profile pr = online.get(id);
        if (pr != null) {
            pr.discordId = discordId;
            pr.discordName = discordName;
        }
        return db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO profiles (uuid, discord_id, discord_name, linked_at) VALUES (?, ?, ?, ?) "
                    + "ON CONFLICT(uuid) DO UPDATE SET discord_id = excluded.discord_id, discord_name = excluded.discord_name, linked_at = excluded.linked_at")) {
                ps.setString(1, id.toString());
                ps.setString(2, discordId);
                ps.setString(3, discordName);
                if (discordId == null) ps.setNull(4, java.sql.Types.INTEGER);
                else ps.setLong(4, System.currentTimeMillis());
                return ps.executeUpdate();
            }
        });
    }

    static String pretty(String id) {
        String s = id.replace('_', ' ').replace('-', ' ');
        return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1);
    }
}
