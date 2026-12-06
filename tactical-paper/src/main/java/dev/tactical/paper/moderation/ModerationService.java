package dev.tactical.paper.moderation;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.engine.moderation.WordFilter;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.audit.AuditService;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.player.PlayerService;
import dev.tactical.paper.storage.Database;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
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
 * Chat and voice moderation. A filter hit ({@code moderation/moderation.yml}: racial, homophobic, sexist words and
 * phrases) blocks the message and punishes per channel: the first time a warning and a {@code first-mute-minutes}
 * (15) mute, every time after that a permanent mute. Muted players cannot chat / talk; staff ({@code
 * tactical.moderation}) are told and can {@code /mute}, {@code /unmute} and look at {@code /mutes}. Chat also has a
 * rate limit and drops repeated messages. Everything is stored in SQLite (mutes, offenses: the category only, never
 * the words).
 */
public final class ModerationService implements Service, Listener {

    public enum Channel { CHAT, VOICE;

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** An active mute ({@code until} null = permanent). */
    public record Mute(Long until, String reason) {
        boolean active(long now) {
            return until == null || until > now;
        }
    }

    public static final String PERMISSION = "tactical.moderation";
    private static final Set<String> MESSAGE_COMMANDS = Set.of("msg", "tell", "w", "whisper", "all", "me", "say", "teammsg", "tm",
            "minecraft:msg", "minecraft:tell", "minecraft:w", "minecraft:me", "minecraft:say", "minecraft:teammsg");

    private static volatile ModerationService instance;
    /** Set while voice chat is being transcribed and checked (players are told when they join). */
    public static volatile boolean voiceModerated;

    private final Plugin plugin;
    private final Path root;
    private final Database db;
    private final PlayerService players;
    private final AuditService audit;
    private final Logger log;
    /** What a word list does on a hit: an offense (mute ladder) or only a warning (chat: the message is not sent). */
    public enum Action { MUTE, WARN }

    /** One channel's word lists: the filter and each category's action. */
    public record Lists(WordFilter filter, Map<String, Action> actions) {
        static final Lists EMPTY = new Lists(new WordFilter(Map.of()), Map.of());

        public Action action(String category) {
            return actions.getOrDefault(category, Action.MUTE);
        }
    }

    private volatile Map<Channel, Lists> lists = Map.of(Channel.CHAT, Lists.EMPTY, Channel.VOICE, Lists.EMPTY);
    private volatile YamlConfiguration settings = new YamlConfiguration();
    private final Map<UUID, EnumMap<Channel, Mute>> mutes = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Long>> recent = new ConcurrentHashMap<>();
    private final Map<UUID, String> lastMessage = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastMessageAt = new ConcurrentHashMap<>();
    /** Players being punished right now (one hit is enough; the rest of a burst is just blocked). */
    private final Set<UUID> punishing = ConcurrentHashMap.newKeySet();

    public ModerationService(Plugin plugin, Path root, Database db, PlayerService players, AuditService audit, Logger log) {
        this.plugin = plugin;
        this.root = root;
        this.db = db;
        this.players = players;
        this.audit = audit;
        this.log = log;
    }

    @Override
    public void enable() throws Exception {
        instance = this;
        reload();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (Player p : Bukkit.getOnlinePlayers()) load(p.getUniqueId());
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
        instance = null;
    }

    public static Optional<ModerationService> get() {
        return Optional.ofNullable(instance);
    }

    /** (Re)reads moderation.yml and word-lists.yml (written from the defaults when missing). */
    public synchronized void reload() throws java.io.IOException {
        Path file = copyDefault("moderation.yml");
        YamlConfiguration conf = YamlConfiguration.loadConfiguration(file.toFile());
        Path wordFile = root.resolve("moderation/word-lists.yml");
        boolean fresh = !Files.exists(wordFile);
        copyDefault("word-lists.yml");
        YamlConfiguration words = YamlConfiguration.loadConfiguration(wordFile.toFile());
        var old = conf.getConfigurationSection("filter"); // before word-lists.yml: one list for chat and voice
        if (old != null) {
            if (fresh) {
                for (String cat : old.getKeys(false)) for (String ch : List.of("chat", "voice")) {
                    words.set(ch + "." + cat + ".action", "mute");
                    words.set(ch + "." + cat + ".entries", old.getStringList(cat));
                }
                words.save(wordFile.toFile());
                log.info("[moderation] moved the word lists from moderation.yml to word-lists.yml (chat and voice)");
            }
            conf.set("filter", null);
            conf.setComments("punishments", List.of("The words and phrases the filter looks for (separately for chat and voice chat) are in word-lists.yml.",
                    "", "What a filter hit does, per channel (chat and voice count separately): the first time a warning and a",
                    "temporary mute of first-mute-minutes; any time after that a permanent mute (staff can lift it with /unmute)."));
            conf.save(file.toFile());
        }
        EnumMap<Channel, Lists> next = new EnumMap<>(Channel.class);
        for (Channel ch : Channel.values()) {
            Map<String, List<String>> cats = new LinkedHashMap<>();
            Map<String, Action> actions = new java.util.HashMap<>();
            var sec = words.getConfigurationSection(ch.id());
            if (sec != null) for (String cat : sec.getKeys(false)) {
                if (sec.isList(cat)) {
                    cats.put(cat, sec.getStringList(cat));
                    actions.put(cat, Action.MUTE);
                    continue;
                }
                var c = sec.getConfigurationSection(cat);
                if (c == null) continue;
                cats.put(cat, c.getStringList("entries"));
                String a = c.getString("action", "mute").toUpperCase(Locale.ROOT);
                try {
                    actions.put(cat, Action.valueOf(a));
                } catch (IllegalArgumentException ex) {
                    log.warning("[moderation] word-lists.yml " + ch.id() + "." + cat + ": unknown action '" + a.toLowerCase(Locale.ROOT)
                            + "' (mute or warn); using mute");
                    actions.put(cat, Action.MUTE);
                }
            }
            Lists l = new Lists(new WordFilter(cats), Map.copyOf(actions));
            next.put(ch, l);
            log.info("[moderation] " + ch.id() + " word filter: " + l.filter().size() + " entries in " + cats.size() + " categories");
        }
        settings = conf;
        lists = next;
    }

    private Path copyDefault(String name) throws java.io.IOException {
        Path file = root.resolve("moderation/" + name);
        if (!Files.exists(file)) {
            Files.createDirectories(file.getParent());
            try (var in = ModerationService.class.getClassLoader().getResourceAsStream("defaults/moderation/" + name)) {
                if (in != null) Files.write(file, in.readAllBytes());
            }
        }
        return file;
    }

    /** The word lists for chat or voice chat. */
    public Lists lists(Channel ch) {
        return lists.get(ch);
    }

    /**
     * A filter hit in chat or voice: an offense (mute ladder) for a {@code mute} list, only a warning for a
     * {@code warn} list. Call on the main thread for voice; chat may call it from the chat thread.
     */
    public void onFilterHit(UUID player, String name, Channel ch, WordFilter.Match hit) {
        if (ch == Channel.CHAT) { // chat: the message is simply not sent, with the reason; never an offense or a mute
            Player p = Bukkit.getPlayer(player);
            if (p != null) deny(p, "Your message was not sent: " + reasonText(hit.category()) + ".");
            return;
        }
        if (lists(ch).action(hit.category()) == Action.MUTE) {
            punish(player, name, ch, hit.category());
            return;
        }
        Player p = Bukkit.getPlayer(player);
        if (p == null) return;
        deny(p, ch == Channel.CHAT ? "Watch your language: that message was not sent." : "Watch your language in voice chat.");
    }

    /** "racist language is not allowed" style reason for a filter category. */
    static String reasonText(String category) {
        return switch (category.toLowerCase(Locale.ROOT)) {
            case "racial" -> "racist language is not allowed";
            case "homophobic" -> "homophobic language is not allowed";
            case "sexist" -> "sexist language is not allowed";
            default -> "that language is not allowed (" + category + ")";
        };
    }

    public YamlConfiguration settings() {
        return settings;
    }

    // ------------------------------------------------------------------ warnings (acknowledged with a code)

    /** Unacknowledged warnings: player -> the code they have to type. Muted in chat and voice until then. */
    private final Map<UUID, String> pendingWarning = new ConcurrentHashMap<>();
    private static final String CODE_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ"; // no I / O (look like 1 / 0)

    private static String newCode() {
        java.security.SecureRandom r = new java.security.SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 6; i++) b.append(CODE_LETTERS.charAt(r.nextInt(CODE_LETTERS.length())));
        return b.toString();
    }

    private void tellWarning(Player p, String code, String category) {
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_WARNING_RED, NamedTextColor.RED, Component.text()
                .append(Component.text("Warning: " + reasonText(category) + ". You are muted until you acknowledge this warning: type ",
                        NamedTextColor.RED))
                .append(Component.text("/acknowledge " + code, NamedTextColor.WHITE))
                .build()));
    }

    /** /acknowledge <code>: the pending warning is acknowledged and the mute it carries ends. */
    private void acknowledge(Player p, String typed) {
        String code = pendingWarning.get(p.getUniqueId());
        if (code == null) {
            p.sendMessage(Component.text("You have no warning to acknowledge.", NamedTextColor.GRAY));
            return;
        }
        if (!code.equalsIgnoreCase(typed.trim())) {
            deny(p, "That is not the code. Type /acknowledge " + code + ".");
            return;
        }
        pendingWarning.remove(p.getUniqueId());
        long now = System.currentTimeMillis();
        UUID id = p.getUniqueId();
        db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement("UPDATE warnings SET acknowledged_at = ? WHERE uuid = ? AND acknowledged_at IS NULL")) {
                ps.setLong(1, now);
                ps.setString(2, id.toString());
                return ps.executeUpdate();
            }
        });
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN, Component.text(
                "Warning acknowledged: you can talk again. The next offenses lead to longer mutes.", NamedTextColor.GREEN)));
        audit.record(p, "WARNING_ACK", id.toString(), "");
    }

    Path root() {
        return root;
    }

    // ------------------------------------------------------------------ mutes

    public Optional<Mute> muted(UUID player, Channel channel) {
        if (pendingWarning.containsKey(player)) return Optional.of(new Mute(null, "unacknowledged warning"));
        EnumMap<Channel, Mute> m = mutes.get(player);
        Mute mute = m == null ? null : m.get(channel);
        return mute != null && mute.active(System.currentTimeMillis()) ? Optional.of(mute) : Optional.empty();
    }

    /** For the voice plugin hook (any thread). */
    public static boolean voiceMuted(UUID player) {
        ModerationService s = instance;
        return s != null && s.muted(player, Channel.VOICE).isPresent();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        load(e.getPlayer().getUniqueId());
        if (voiceModerated) e.getPlayer().sendMessage(ChatStyle.line(HudGlyphs.CHAT_INFO, NamedTextColor.GRAY, Component.text(
                "Voice chat is moderated: speech is turned into text on this server (never stored or sent anywhere) "
                        + "to catch racist, homophobic and sexist language.", NamedTextColor.GRAY)));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        mutes.remove(id);
        pendingWarning.remove(id);
        recent.remove(id);
        lastMessage.remove(id);
        lastMessageAt.remove(id);
    }

    private void load(UUID id) {
        long now = System.currentTimeMillis();
        db.async(c -> {
            EnumMap<Channel, Mute> out = new EnumMap<>(Channel.class);
            try (PreparedStatement ps = c.prepareStatement("""
                    SELECT channel, expires_at, reason FROM mutes WHERE uuid = ? AND revoked_at IS NULL
                    AND (expires_at IS NULL OR expires_at > ?) ORDER BY created_at""")) {
                ps.setString(1, id.toString());
                ps.setLong(2, now);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Channel ch = Channel.valueOf(rs.getString(1).toUpperCase(Locale.ROOT));
                        long exp = rs.getLong(2);
                        Mute mu = new Mute(rs.wasNull() ? null : exp, rs.getString(3));
                        Mute had = out.get(ch);
                        if (had == null || mu.until() == null || (had.until() != null && mu.until() > had.until())) out.put(ch, mu);
                    }
                }
            }
            return out;
        }).thenAccept(m -> {
            if (Bukkit.getPlayer(id) != null) mutes.put(id, m);
        });
        db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT code, category FROM warnings WHERE uuid = ? AND acknowledged_at IS NULL ORDER BY created_at DESC LIMIT 1")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? new String[]{rs.getString(1), rs.getString(2)} : null;
                }
            }
        }).thenAcceptAsync(w -> {
            Player p = Bukkit.getPlayer(id);
            if (w == null || p == null) return;
            pendingWarning.put(id, w[0]);
            tellWarning(p, w[0], w[1]);
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    /** Adds a mute ({@code minutes} null = permanent) by {@code staff} (null = automatic). */
    private CompletableFuture<Void> addMute(UUID player, Channel ch, Long minutes, String reason, UUID staff) {
        long now = System.currentTimeMillis();
        Long until = minutes == null ? null : now + minutes * 60_000L;
        mutes.computeIfAbsent(player, k -> new EnumMap<>(Channel.class)).put(ch, new Mute(until, reason));
        return db.async(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO mutes (uuid, channel, reason, staff_uuid, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, player.toString());
                ps.setString(2, ch.id());
                ps.setString(3, reason);
                ps.setString(4, staff == null ? null : staff.toString());
                ps.setLong(5, now);
                if (until == null) ps.setNull(6, java.sql.Types.INTEGER);
                else ps.setLong(6, until);
                return ps.executeUpdate();
            }
        }).thenApply(x -> null);
    }

    static String describe(Long minutes) {
        if (minutes == null) return "permanently";
        if (minutes % (60 * 24) == 0) return "for " + minutes / (60 * 24) + (minutes == 60 * 24 ? " day" : " days");
        if (minutes % 60 == 0) return "for " + minutes / 60 + (minutes == 60 ? " hour" : " hours");
        return "for " + minutes + (minutes == 1 ? " minute" : " minutes");
    }

    static String remaining(Mute m) {
        if (m.until() == null) return "permanently";
        long s = Math.max(0, (m.until() - System.currentTimeMillis()) / 1000);
        return s >= 3600 ? String.format("for %dh %02dm", s / 3600, s / 60 % 60) : String.format("for %dm %02ds", s / 60, s % 60);
    }

    /** The punishment for each offense in turn (the last repeats): "warn", a duration ("6h", "1d", "7d", "30m") or "perm". */
    private List<String> ladder() {
        List<String> l = settings.getStringList("punishments.ladder");
        return l.isEmpty() ? List.of("warn", "warn", "6h", "1d", "7d", "perm") : l;
    }

    /** Minutes of a ladder step ("6h" -> 360), null for "perm", -1 for "warn" or anything unreadable. */
    static Long stepMinutes(String step) {
        String s = step.trim().toLowerCase(Locale.ROOT);
        if (s.equals("perm") || s.equals("permanent")) return null;
        try {
            long n = Long.parseLong(s.substring(0, s.length() - 1));
            return switch (s.charAt(s.length() - 1)) {
                case 'm' -> n;
                case 'h' -> n * 60;
                case 'd' -> n * 60 * 24;
                case 'w' -> n * 60 * 24 * 7;
                default -> -1L;
            };
        } catch (RuntimeException ex) {
            return -1L;
        }
    }

    /**
     * A filter hit (voice chat): logged (category only), then the next step of the ladder ({@code punishments.ladder}):
     * by default two warnings (muted until acknowledged with /acknowledge and a code), then muted for 6 hours, a day,
     * a week, and for good. Staff are told.
     */
    public void punish(UUID player, String name, Channel ch, String category) {
        if (!punishing.add(player)) return;
        long now = System.currentTimeMillis();
        db.transaction(c -> {
            int before;
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM offenses WHERE uuid = ? AND channel = ?")) {
                ps.setString(1, player.toString());
                ps.setString(2, ch.id());
                try (ResultSet rs = ps.executeQuery()) {
                    before = rs.next() ? rs.getInt(1) : 0;
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO offenses (uuid, channel, category, created_at) VALUES (?, ?, ?, ?)")) {
                ps.setString(1, player.toString());
                ps.setString(2, ch.id());
                ps.setString(3, category);
                ps.setLong(4, now);
                ps.executeUpdate();
            }
            return before;
        }).thenAcceptAsync(before -> {
            List<String> ladder = ladder();
            String step = ladder.get(Math.min(before, ladder.size() - 1));
            Long minutes = stepMinutes(step);
            Player p = Bukkit.getPlayer(player);
            String where = ch == Channel.CHAT ? "chat" : "voice chat";
            if (minutes != null && minutes < 0) { // a warning: muted everywhere until acknowledged
                String code = newCode();
                pendingWarning.put(player, code);
                db.async(c -> {
                    try (PreparedStatement ps = c.prepareStatement(
                            "INSERT INTO warnings (uuid, channel, category, code, created_at) VALUES (?, ?, ?, ?, ?)")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, ch.id());
                        ps.setString(3, category);
                        ps.setString(4, code);
                        ps.setLong(5, now);
                        return ps.executeUpdate();
                    }
                }).whenComplete((v, t) -> punishing.remove(player));
                if (p != null) {
                    tellWarning(p, code, category);
                    p.playSound(p, org.bukkit.Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.5f);
                }
                staffNotice(Component.text(name + " was warned in " + where + " (filter: " + category + ", offense " + (before + 1) + ")", NamedTextColor.GOLD));
                audit.record(Bukkit.getConsoleSender(), "AUTO_WARN", player.toString(), "channel=" + ch.id() + " category=" + category);
                return;
            }
            String reason = "Filter: " + category + " (offense " + (before + 1) + ")";
            addMute(player, ch, minutes, reason, null).whenComplete((v, t) -> punishing.remove(player));
            if (p != null) {
                p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_WARNING_RED, NamedTextColor.RED, Component.text(
                        reasonText(category) + ". You are muted in " + where + " " + describe(minutes) + ".", NamedTextColor.RED)));
                p.playSound(p, org.bukkit.Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.5f);
            }
            staffNotice(Component.text(name + " was muted in " + where + " " + describe(minutes) + " (filter: " + category + ")", NamedTextColor.GOLD));
            audit.record(Bukkit.getConsoleSender(), "AUTO_MUTE", player.toString(), "channel=" + ch.id() + " category=" + category
                    + " minutes=" + (minutes == null ? "permanent" : minutes));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    void staffNotice(Component text) {
        Component line = Component.text("[Mod] ", NamedTextColor.DARK_RED).append(text);
        for (Player s : Bukkit.getOnlinePlayers()) if (s.hasPermission(PERMISSION)) s.sendMessage(line);
        Bukkit.getConsoleSender().sendMessage(line);
    }

    // ------------------------------------------------------------------ chat

    private static void deny(Player p, String text) {
        p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_WARNING_RED, NamedTextColor.RED, Component.text(text, NamedTextColor.RED)));
    }

    /** Returns true (and tells the player why) when the message may not be sent. */
    private boolean blocks(Player p, String text, boolean spamCheck) {
        UUID id = p.getUniqueId();
        String pending = pendingWarning.get(id);
        if (pending != null) {
            deny(p, "You are muted until you acknowledge your warning: type /acknowledge " + pending + ".");
            return true;
        }
        Optional<Mute> m = muted(id, Channel.CHAT);
        if (m.isPresent()) {
            deny(p, "You are muted in chat " + remaining(m.get()) + ".");
            return true;
        }
        Optional<WordFilter.Match> hit = lists(Channel.CHAT).filter().find(text);
        if (hit.isPresent()) {
            onFilterHit(id, p.getName(), Channel.CHAT, hit.get());
            return true;
        }
        if (!spamCheck || p.hasPermission(PERMISSION)) return false;
        long now = System.currentTimeMillis();
        int max = Math.max(1, settings.getInt("chat.rate-limit.messages", 5));
        long window = Math.max(1, settings.getInt("chat.rate-limit.seconds", 5)) * 1000L;
        Deque<Long> q = recent.computeIfAbsent(id, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > window) q.pollFirst();
            if (q.size() >= max) {
                deny(p, "You are sending messages too fast.");
                return true;
            }
            q.addLast(now);
        }
        String norm = text.trim().toLowerCase(Locale.ROOT);
        long dup = Math.max(0, settings.getInt("chat.duplicate-seconds", 15)) * 1000L;
        if (norm.equals(lastMessage.get(id)) && now - lastMessageAt.getOrDefault(id, 0L) < dup) {
            deny(p, "You already sent that.");
            return true;
        }
        lastMessage.put(id, norm);
        lastMessageAt.put(id, now);
        return false;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        String text = PlainTextComponentSerializer.plainText().serialize(e.message());
        if (blocks(e.getPlayer(), text, true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMessageCommand(PlayerCommandPreprocessEvent e) {
        String[] parts = e.getMessage().substring(1).split(" ", 2);
        if (parts.length < 2 || !MESSAGE_COMMANDS.contains(parts[0].toLowerCase(Locale.ROOT))) return;
        if (blocks(e.getPlayer(), parts[1], true)) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ staff commands

    /** "15m", "2h", "1d", "perm" -> minutes (null = permanent); -1 if invalid. */
    static long parseMinutes(String s) {
        s = s.toLowerCase(Locale.ROOT);
        if (s.equals("perm") || s.equals("permanent")) return Long.MIN_VALUE;
        try {
            long n = Long.parseLong(s.substring(0, s.length() - 1));
            return switch (s.charAt(s.length() - 1)) {
                case 'm' -> n;
                case 'h' -> n * 60;
                case 'd' -> n * 60 * 24;
                default -> -1;
            };
        } catch (RuntimeException ex) {
            return -1;
        }
    }

    private CompletableFuture<Optional<UUID>> resolve(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(Optional.of(online.getUniqueId()));
        return players.findByName(name);
    }

    private static List<Channel> channels(String which) {
        return switch (which.toLowerCase(Locale.ROOT)) {
            case "chat" -> List.of(Channel.CHAT);
            case "voice" -> List.of(Channel.VOICE);
            default -> List.of(Channel.CHAT, Channel.VOICE);
        };
    }

    private void mute(CommandSender by, String name, String duration, String which, String reason) {
        long minutes = parseMinutes(duration);
        if (minutes == -1 || minutes == 0) {
            by.sendMessage(Component.text("Duration must look like 15m, 2h, 1d or perm.", NamedTextColor.RED));
            return;
        }
        resolve(name).thenAcceptAsync(found -> {
            if (found.isEmpty()) {
                by.sendMessage(Component.text("No player called '" + name + "' has played here.", NamedTextColor.RED));
                return;
            }
            Long mins = minutes == Long.MIN_VALUE ? null : minutes;
            UUID staff = by instanceof Player sp ? sp.getUniqueId() : null;
            for (Channel ch : channels(which)) addMute(found.get(), ch, mins, reason, staff);
            Player t = Bukkit.getPlayer(found.get());
            String where = which.equalsIgnoreCase("chat") ? "chat" : which.equalsIgnoreCase("voice") ? "voice chat" : "chat and voice chat";
            if (t != null) deny(t, "You were muted in " + where + " " + describe(mins) + ": " + reason);
            staffNotice(Component.text(by.getName() + " muted " + name + " in " + where + " " + describe(mins) + ": " + reason, NamedTextColor.GOLD));
            audit.record(by, "MUTE", found.get().toString(), "channel=" + which + " minutes=" + (mins == null ? "permanent" : mins) + " reason=" + reason);
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private void unmute(CommandSender by, String name, String which) {
        resolve(name).thenAcceptAsync(found -> {
            if (found.isEmpty()) {
                by.sendMessage(Component.text("No player called '" + name + "' has played here.", NamedTextColor.RED));
                return;
            }
            UUID id = found.get();
            List<Channel> chs = channels(which);
            EnumMap<Channel, Mute> m = mutes.get(id);
            if (m != null) for (Channel ch : chs) m.remove(ch);
            long now = System.currentTimeMillis();
            String staff = by instanceof Player sp ? sp.getUniqueId().toString() : "console";
            db.async(c -> {
                int n = 0;
                for (Channel ch : chs) {
                    try (PreparedStatement ps = c.prepareStatement(
                            "UPDATE mutes SET revoked_by = ?, revoked_at = ? WHERE uuid = ? AND channel = ? AND revoked_at IS NULL")) {
                        ps.setString(1, staff);
                        ps.setLong(2, now);
                        ps.setString(3, id.toString());
                        ps.setString(4, ch.id());
                        n += ps.executeUpdate();
                    }
                }
                return n;
            });
            Player t = Bukkit.getPlayer(id);
            if (t != null) t.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN, Component.text("You are no longer muted.", NamedTextColor.GREEN)));
            staffNotice(Component.text(by.getName() + " unmuted " + name + " (" + which + ")", NamedTextColor.GOLD));
            audit.record(by, "UNMUTE", id.toString(), "channel=" + which);
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private void history(CommandSender by, String name) {
        resolve(name).thenCompose(found -> found.isEmpty() ? CompletableFuture.completedFuture(null) : db.async(c -> {
            List<String> lines = new ArrayList<>();
            UUID id = found.get();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT channel, category, COUNT(*) FROM offenses WHERE uuid = ? GROUP BY channel, category")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) lines.add("offenses: " + rs.getString(1) + " / " + rs.getString(2) + " x" + rs.getInt(3));
                }
            }
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT channel, reason, created_at, expires_at, revoked_at FROM mutes WHERE uuid = ? ORDER BY created_at DESC LIMIT 10")) {
                ps.setString(1, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long exp = rs.getLong(4);
                        boolean perm = rs.wasNull();
                        rs.getLong(5);
                        boolean revoked = !rs.wasNull();
                        String state = revoked ? "lifted" : perm ? "PERMANENT" : exp > now ? "active" : "expired";
                        lines.add("mute " + rs.getString(1) + " [" + state + "] " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm")
                                .format(new java.util.Date(rs.getLong(3))) + " - " + rs.getString(2));
                    }
                }
            }
            return lines;
        })).thenAcceptAsync(lines -> {
            if (lines == null) {
                by.sendMessage(Component.text("No player called '" + name + "' has played here.", NamedTextColor.RED));
                return;
            }
            by.sendMessage(Component.text("== " + name + " ==", NamedTextColor.GOLD));
            if (lines.isEmpty()) by.sendMessage(Component.text("Nothing on record.", NamedTextColor.GRAY));
            for (String l : lines) by.sendMessage(Component.text(l, NamedTextColor.GRAY));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> onlineNames() {
        return (ctx, b) -> {
            for (Player o : Bukkit.getOnlinePlayers()) if (o.getName().toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(o.getName());
            return b.buildFuture();
        };
    }

    public List<LiteralCommandNode<CommandSourceStack>> commands() {
        var chan = (com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack>) (ctx, b) -> {
            for (String s : List.of("all", "chat", "voice")) if (s.startsWith(b.getRemainingLowerCase())) b.suggest(s);
            return b.buildFuture();
        };
        LiteralCommandNode<CommandSourceStack> mute = Commands.literal("mute")
                .requires(src -> src.getSender().hasPermission(PERMISSION))
                .then(Commands.argument("player", StringArgumentType.word()).suggests(onlineNames())
                        .then(Commands.argument("duration", StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    for (String s : List.of("15m", "1h", "1d", "7d", "perm")) b.suggest(s);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> {
                                    mute(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"),
                                            StringArgumentType.getString(ctx, "duration"), "all", "Muted by staff");
                                    return 1;
                                })
                                .then(Commands.argument("channel", StringArgumentType.word()).suggests(chan)
                                        .executes(ctx -> {
                                            mute(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"),
                                                    StringArgumentType.getString(ctx, "duration"), StringArgumentType.getString(ctx, "channel"), "Muted by staff");
                                            return 1;
                                        })
                                        .then(Commands.argument("reason", StringArgumentType.greedyString()).executes(ctx -> {
                                            mute(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"),
                                                    StringArgumentType.getString(ctx, "duration"), StringArgumentType.getString(ctx, "channel"),
                                                    StringArgumentType.getString(ctx, "reason"));
                                            return 1;
                                        })))))
                .build();
        LiteralCommandNode<CommandSourceStack> unmute = Commands.literal("unmute")
                .requires(src -> src.getSender().hasPermission(PERMISSION))
                .then(Commands.argument("player", StringArgumentType.word()).suggests(onlineNames())
                        .executes(ctx -> {
                            unmute(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"), "all");
                            return 1;
                        })
                        .then(Commands.argument("channel", StringArgumentType.word()).suggests(chan).executes(ctx -> {
                            unmute(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"), StringArgumentType.getString(ctx, "channel"));
                            return 1;
                        })))
                .build();
        LiteralCommandNode<CommandSourceStack> mutes = Commands.literal("mutes")
                .requires(src -> src.getSender().hasPermission(PERMISSION))
                .then(Commands.argument("player", StringArgumentType.word()).suggests(onlineNames()).executes(ctx -> {
                    history(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player"));
                    return 1;
                }))
                .build();
        LiteralCommandNode<CommandSourceStack> moderation = Commands.literal("moderation")
                .requires(src -> src.getSender().hasPermission(PERMISSION))
                .then(Commands.literal("reload").executes(ctx -> {
                    var s = ctx.getSource().getSender();
                    try {
                        reload();
                        s.sendMessage(Component.text("Moderation reloaded: chat " + lists(Channel.CHAT).filter().size()
                                + " entries, voice " + lists(Channel.VOICE).filter().size() + " entries.", NamedTextColor.GREEN));
                    } catch (Exception ex) {
                        s.sendMessage(Component.text("Reload failed: " + ex.getMessage(), NamedTextColor.RED));
                    }
                    return 1;
                }))
                .build();
        LiteralCommandNode<CommandSourceStack> ack = Commands.literal("acknowledge")
                .then(Commands.argument("code", StringArgumentType.word()).executes(ctx -> {
                    if (ctx.getSource().getSender() instanceof Player p) acknowledge(p, StringArgumentType.getString(ctx, "code"));
                    return 1;
                }))
                .build();
        return List.of(mute, unmute, mutes, moderation, ack);
    }
}
