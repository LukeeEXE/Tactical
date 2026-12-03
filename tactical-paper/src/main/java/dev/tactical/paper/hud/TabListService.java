package dev.tactical.paper.hud;

import dev.tactical.engine.match.MatchFlow;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.stats.MatchStats;
import dev.tactical.paper.stats.StatsTracker;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.ToIntFunction;

/**
 * The tab list of match players: a scoreboard in the tab list header, two team columns side by side (the viewer's team
 * on the left): the team header (score, name, stat legend, team money), then one row per player (head, or a skull when
 * dead; name, greyed when dead; kills, deaths, assists, money). Opponents' money only updates outside the buy phase. The footer reads
 * {@code <mode>  Round <n>  [W] [L] ... [/] [/]} (the viewer's team's rounds, then the rounds still needed to win). The usual player rows are hidden (unlisted) for match players and come back
 * when they leave the match. Rows are pixel-aligned with negative-space advances, every line padded to one width
 * (the client centres each header line).
 */
public final class TabListService implements Service {

    private static final int COL = 220;
    /** The client draws a row's head 8 px wide and starts the text 1 px after it. */
    private static final int HEAD_STEP = 9;
    /** Centres of the kills / deaths / assists columns (icon in the header, number in the rows). */
    private static final int[] STAT_CENTER = {126, 150, 174};
    /** Name and its icons end before this x, so the first stat column always starts in the same place. */
    private static final int NAME_END = 116;
    private static final char[] STAT_ICON = {HudGlyphs.STAT_KILLS, HudGlyphs.STAT_DEATHS, HudGlyphs.STAT_ASSISTS};
    /** Right edge of the money column ("$" in the header, the amount in the rows). */
    private static final int MONEY_RIGHT = 216;

    private final Plugin plugin;
    private final MatchService matches;
    private final StatsTracker stats;
    private final ConfigService config;
    private final ToIntFunction<Player> money;
    /** Players whose tab list we changed (header/footer and unlisted rows). */
    private final Set<UUID> styled = new HashSet<>();
    /**
     * Money as opponents see it: updated whenever it is NOT the buy phase, frozen during it, so nobody can watch what
     * the other team buys live (their own team's money is always live).
     */
    /** A teammate's voice chat state icon (font {@link #VOICE_FONT}), or null for none; set when voice chat is installed. */
    public static volatile java.util.function.Function<UUID, Character> voiceIcon = id -> null;
    private static final net.kyori.adventure.key.Key VOICE_FONT = net.kyori.adventure.key.Key.key("tactical",
            dev.tactical.engine.pack.PackBuilder.VOICE_FONT);
    private final Map<dev.tactical.engine.id.MatchId, Map<UUID, Integer>> publicMoney = new java.util.HashMap<>();
    private BukkitTask task;
    private final FakeTabEntries fake;
    /** What each viewer's client currently has in its fake rows: per slot the skin owner (null = blank) and text. */
    private final Map<UUID, Slot[]> sent = new java.util.HashMap<>();
    /** Built-in invisible head (docs/blank_head_skin.png: head in #25281E, which the GUI shader does not draw). */
    private static final String BLANK_VALUE = "ewogICJ0aW1lc3RhbXAiIDogMTc5NjA1NjcwOTY1MiwKICAicHJvZmlsZUlkIiA6ICJiMWQ4MTJlYzI4YTU0NDNhOTUxODhmNDkyZjVjYzIyMSIsCiAgInByb2ZpbGVOYW1lIiA6ICJzcGlmZnRvcGlhMyIsCiAgInNpZ25hdHVyZVJlcXVpcmVkIiA6IHRydWUsCiAgInRleHR1cmVzIiA6IHsKICAgICJTS0lOIiA6IHsKICAgICAgInVybCIgOiAiaHR0cDovL3RleHR1cmVzLm1pbmVjcmFmdC5uZXQvdGV4dHVyZS9lMmYzZTI0NTljY2QyNWIxY2YyZjU4ZWJkN2VmZTQyNWZmMjg3NjA5YzM1NWZkYWZlNjE0MzExODM4ZTRiNTRhIgogICAgfQogIH0KfQ==";
    private static final String BLANK_SIGNATURE = "MSNnygnO3qqLDQfe7cS3WVi62rgBpqxFsQgTuRqyPuotKl4BXBAkN0obIgGslY6FyulsY4wLAMavpz8gmib+geszbeJTAOmQx3ziyICB3xO1zuufsaBmHqBKYaPocO72/O2BgSElKKhQkAWaxc47yJiJhc6JE83PUIOXA6hYNyWgH7+dAOarIlXm5G6pHvmHpB/wbSCxfKXCJHq8MUyRfeb5sClyAjSq+ZK+sH9xyUAy7gpAo73sW3ubHWILGiZxHjslUsZotp4iERXSI/BZOvDcOTecJG9xMcQY+5vTOIMk7/J+nEKLyB5Z3VpKH8FQ4C3O56GxViVMETdlKjwDU3am0s5PtZmmVVGfKr6iNlyxHxRlfPNgyqFTSH0qpo4o59liADr6P4qTA9H0uYXAyVk2rjXH3T5NjFokKwOm5h54xLtoHBH0MBQcXS9NF4yDBVVtK662/5AcYliFavC+hVV2OxozOsXiRRiuJhBPHe3QYtiAsNFCFaubHDWOwvK8rr7zLD8qTaxpmjTGjGr5luqsQsUaYiTjZW/bopzFsyHaA+nlF9n6zFt10+oURjmU9GmLd1rZFjfti64WZT+6MKG46Qpfcuene9Usn3OvHf9frXHW8XlAfmUdhKPeE1uKAtqRBebAATvKvB6jGPcM+YPzjqo+khzHSU0FMc51OuA=";
    private java.util.Collection<com.destroystokyo.paper.profile.ProfileProperty> blankSkin =
            List.of(new com.destroystokyo.paper.profile.ProfileProperty("textures", BLANK_VALUE, BLANK_SIGNATURE));

    /**
     * Two columns of as many rows as the bigger team needs: the client only splits the rows into two columns once
     * there are more than 20, so a column has at least {@value #MIN_ROWS} rows (at most {@value #MAX_ROWS}).
     */
    private static final int MIN_ROWS = 11, MAX_ROWS = 20;

    private record Slot(UUID skinOwner, Component text) {
    }

    private static UUID slotId(int i) {
        return UUID.nameUUIDFromBytes(("tactical-tab-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public TabListService(Plugin plugin, MatchService matches, StatsTracker stats, ConfigService config, ToIntFunction<Player> money) {
        this.plugin = plugin;
        this.matches = matches;
        this.stats = stats;
        this.config = config;
        this.money = money;
        this.fake = new FakeTabEntries(plugin);
    }

    @Override
    public void enable() {
        loadBlankSkin();
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 10L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        for (UUID id : styled) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) restore(p);
        }
        styled.clear();
    }

    private void tick() {
        Set<UUID> now = new HashSet<>();
        publicMoney.keySet().removeIf(id -> matches.matches().stream().noneMatch(x -> x.id().equals(id)));
        for (GameMatch m : matches.matches()) {
            Map<UUID, Integer> pub = publicMoney.computeIfAbsent(m.id(), k -> new java.util.HashMap<>());
            if (m.state() != dev.tactical.engine.state.MatchState.BUY_PHASE) {
                for (MatchMember x : m.members()) {
                    Player p = Bukkit.getPlayer(x.uuid());
                    if (p != null) pub.put(x.uuid(), money.applyAsInt(p));
                }
            }
            for (Player viewer : m.onlinePlayers()) {
                now.add(viewer.getUniqueId());
                render(m, viewer);
                for (Player other : Bukkit.getOnlinePlayers()) {
                    try {
                        if (viewer.isListed(other)) viewer.unlistPlayer(other); // the scoreboard replaces the rows
                    } catch (RuntimeException ignored) {
                        // e.g. a player that cannot be unlisted for this viewer: keep its row
                    }
                }
            }
        }
        for (UUID id : new HashSet<>(styled)) {
            if (now.contains(id)) continue;
            Player p = Bukkit.getPlayer(id);
            if (p != null) restore(p);
            else sent.remove(id);
            styled.remove(id);
        }
        styled.addAll(now);
    }

    /**
     * Optional {@code hud/tab.yml}: {@code blank-skin: { value, signature }}, a signed skin (e.g. plain grey from
     * mineskin.org) overriding the built-in invisible head for the header, empty rows and dead players.
     */
    private void loadBlankSkin() {
        java.io.File f = config.root().resolve("hud").resolve("tab.yml").toFile();
        if (!f.exists()) return;
        var y = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(f);
        String value = y.getString("blank-skin.value"), signature = y.getString("blank-skin.signature");
        if (value != null && !value.isBlank()) {
            blankSkin = List.of(new com.destroystokyo.paper.profile.ProfileProperty("textures", value, signature));
        }
    }

    private void restore(Player p) {
        Slot[] had = sent.remove(p.getUniqueId());
        if (had != null) {
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < had.length; i++) ids.add(slotId(i));
            fake.remove(p, ids);
        }
        p.sendPlayerListHeaderAndFooter(Component.empty(), Component.empty());
        for (Player other : Bukkit.getOnlinePlayers()) if (!p.isListed(other) && p.canSee(other)) p.listPlayer(other);
    }

    // ------------------------------------------------------------------ rendering

    /** A line being built with its exact width in pixels. */
    private static final class Row {
        final TextComponent.Builder b = Component.text();
        int x;

        Row text(String s, TextColor c) {
            b.append(Component.text(s, c));
            x += HudText.vanillaWidth(s);
            return this;
        }

        Row bold(String s, TextColor c) {
            b.append(Component.text(s, c).decorate(TextDecoration.BOLD));
            x += HudText.vanillaWidth(s) + s.length();
            return this;
        }

        Row icon(char glyph, TextColor tint) {
            Component i = ChatStyle.icon(glyph);
            b.append(tint == null ? i : i.color(tint));
            x += ChatStyle.advance(glyph);
            return this;
        }

        Row component(Component c, int width) {
            b.append(c);
            x += width;
            return this;
        }

        Row to(int target) {
            if (target > x) {
                b.append(TextOffsets.space(target - x));
                x = target;
            }
            return this;
        }

        /** Starts the row with its light stripe (zero advance). */
        Row stripe() {
            b.append(HudShapes.rect(HudGlyphs.TAB_ROW, COL, "hud_chat", NamedTextColor.WHITE)).append(TextOffsets.space(-COL));
            return this;
        }

        /** Moves to where something {@code inkWidth} px wide is centred on {@code center}. */
        Row centred(int center, int inkWidth) {
            return to(Math.max(x + 2, center - inkWidth / 2));
        }

        /** Text whose ink ends at {@code right}. */
        Row rightAligned(int right, String s, TextColor c) {
            to(Math.max(x + 2, right - (HudText.vanillaWidth(s) - 1)));
            return text(s, c);
        }

        /** A number whose right edge is at {@code right}, followed by an icon. */
        Row stat(String value, int right, char icon, TextColor color) {
            to(Math.max(x + 2, right - HudText.vanillaWidth(value)));
            text(value, color);
            to(x + 1);
            return icon(icon, null);
        }
    }

    /** A row's text and whose skin its head shows (null = the blank skin). */
    private record Line(UUID skinOwner, String ownerName, Row row) {
    }

    private void render(GameMatch m, Player viewer) {
        MatchMember me = m.member(viewer.getUniqueId()).orElse(null);
        TeamId left = me != null ? me.team() : TeamId.A;
        TeamId right = left.other();
        Map<UUID, MatchStats> st = stats.stats(m.id());
        Map<UUID, Integer> pub = publicMoney.getOrDefault(m.id(), Map.of());
        List<Line> a = column(m, left, st, null); // your own team: live money
        List<Line> b = column(m, right, st, me == null ? null : pub); // opponents: as of the end of the last buy phase
        viewer.sendPlayerListHeaderAndFooter(Component.empty(), footer(m, left));
        if (!fake.available()) return;
        int rows = Math.max(MIN_ROWS, Math.min(MAX_ROWS, Math.max(a.size(), b.size())));
        int slots = 2 * rows;
        Slot[] want = new Slot[slots];
        String[] names = new String[slots];
        for (int i = 0; i < slots; i++) {
            List<Line> col = i < rows ? a : b;
            int r = i % rows;
            Line l = r < col.size() ? col.get(r) : null;
            Row row = l == null ? new Row() : l.row();
            row.to(COL);
            want[i] = new Slot(l == null ? null : l.skinOwner(), row.b.build());
            names[i] = l == null ? null : l.ownerName();
        }
        Slot[] had = sent.get(viewer.getUniqueId());
        List<FakeTabEntries.Row> add = new ArrayList<>(), text = new ArrayList<>();
        List<UUID> remove = new ArrayList<>();
        for (int i = 0; i < slots; i++) {
            FakeTabEntries.Row row = new FakeTabEntries.Row(slotId(i), String.format("tab%02d", i),
                    want[i].skinOwner() == null ? blankSkin : Heads.textures(want[i].skinOwner(), names[i]),
                    want[i].text(), slots - i);
            if (had == null || i >= had.length) {
                add.add(row);
            } else if (!java.util.Objects.equals(had[i].skinOwner(), want[i].skinOwner()) || had.length != slots) {
                remove.add(slotId(i)); // a new head (or a new place in the order) needs a new row
                add.add(row);
            } else if (!had[i].text().equals(want[i].text())) {
                text.add(row);
            }
        }
        if (had != null) for (int i = slots; i < had.length; i++) remove.add(slotId(i)); // rows no longer needed
        fake.remove(viewer, remove);
        fake.add(viewer, add);
        fake.text(viewer, text);
        sent.put(viewer.getUniqueId(), want);
    }

    /** The kit's icon texture as an inline sprite (8 px), or null without a kit. */
    private Component kitIcon(String kitId) {
        if (kitId == null) return null;
        dev.tactical.paper.config.KitDefinition k = config.kits().get(kitId);
        if (k == null) return null;
        net.kyori.adventure.key.Key sprite;
        if (k.iconModel() != null && net.kyori.adventure.key.Key.parseable(k.iconModel())) {
            net.kyori.adventure.key.Key m = net.kyori.adventure.key.Key.key(k.iconModel());
            sprite = net.kyori.adventure.key.Key.key(m.namespace(), "item/" + m.value());
        } else {
            org.bukkit.Material mat = org.bukkit.Material.matchMaterial(k.iconMaterial());
            if (mat == null || mat.isBlock()) return null;
            sprite = net.kyori.adventure.key.Key.key("minecraft", "item/" + mat.getKey().getKey());
        }
        return Component.object(net.kyori.adventure.text.object.ObjectContents.sprite(
                net.kyori.adventure.key.Key.key("minecraft", "items"), sprite));
    }

    private int cash(MatchMember x, Map<UUID, Integer> frozen) {
        if (frozen != null) return frozen.getOrDefault(x.uuid(), -1);
        Player p = Bukkit.getPlayer(x.uuid());
        return p == null ? -1 : money.applyAsInt(p);
    }

    /** {@code frozen}: money to show instead of the live balance (opponents), or null for live money. */
    private List<Line> column(GameMatch m, TeamId team, Map<UUID, MatchStats> st, Map<UUID, Integer> frozen) {
        MatchFlow f = m.flow();
        UUID carrier = NametagService.carrierOf(m).orElse(null);
        List<MatchMember> members = new ArrayList<>(m.members().stream().filter(x -> x.team() == team).toList());
        members.sort(Comparator.comparingInt((MatchMember x) -> st.getOrDefault(x.uuid(), new MatchStats()).kills).reversed()
                .thenComparing(MatchMember::name));
        TextColor color = TeamStyle.color(team);
        List<Line> rows = new ArrayList<>();
        // team header: banner and team name, then the column legend
        Row h = new Row();
        h.icon(HudGlyphs.CHAT_TEAM, color).text(" ", NamedTextColor.WHITE).text(TeamStyle.roleName(f.sideOf(team)), color);
        for (int i = 0; i < 3; i++) h.centred(STAT_CENTER[i], ChatStyle.advance(STAT_ICON[i]) - 1).icon(STAT_ICON[i], null);
        h.rightAligned(MONEY_RIGHT, "$", NamedTextColor.WHITE);
        rows.add(new Line(null, null, h));
        for (MatchMember x : members) {
            boolean alive = f.participant(x.uuid()).map(Participant::active).orElse(false);
            MatchStats s = st.getOrDefault(x.uuid(), new MatchStats());
            Row r = new Row();
            // dead: the head turns into the skull (blank skin + the skull drawn where the head goes)
            boolean skullHead = !alive && !blankSkin.isEmpty();
            if (skullHead) {
                int adv = ChatStyle.advance(HudGlyphs.CHAT_KILL);
                r.b.append(TextOffsets.space(-HEAD_STEP)).append(ChatStyle.icon(HudGlyphs.CHAT_KILL).color(NamedTextColor.GRAY))
                        .append(TextOffsets.space(HEAD_STEP - adv));
            } else if (!alive) {
                r.icon(HudGlyphs.CHAT_KILL, NamedTextColor.GRAY).text(" ", NamedTextColor.GRAY);
            }
            Component kit = kitIcon(f.participant(x.uuid()).map(Participant::currentKit).orElse(null));
            if (kit != null) r.component(kit, 8).to(r.x + 2);
            String name = x.name().length() > 16 ? x.name().substring(0, 16) : x.name();
            // own team only: the bomb carrier's bomb and voice chat state (muted / voice off / no voice chat)
            Character voice = frozen == null && !x.virtual() ? voiceIcon.apply(x.uuid()) : null;
            boolean bomb = frozen == null && alive && carrier != null && carrier.equals(x.uuid());
            int icons = (bomb ? 2 + ChatStyle.advance(HudGlyphs.CHAT_BOMB_HUD) : 0)
                    + (voice != null ? 2 + dev.tactical.engine.pack.PackBuilder.VOICE_ICON_ADVANCE : 0);
            // the name is shortened if needed so the icons never push the stats out of their columns
            int room = NAME_END - r.x - icons;
            while (name.length() > 1 && HudText.vanillaWidth(name) > room) name = name.substring(0, name.length() - 1);
            r.text(name, alive ? color : NamedTextColor.DARK_GRAY);
            if (bomb) r.to(r.x + 2).icon(HudGlyphs.CHAT_BOMB_HUD, null);
            if (voice != null) {
                r.to(r.x + 2);
                r.component(Component.text(String.valueOf(voice)).font(VOICE_FONT).color(NamedTextColor.WHITE)
                        .shadowColor(net.kyori.adventure.text.format.ShadowColor.none()), dev.tactical.engine.pack.PackBuilder.VOICE_ICON_ADVANCE);
            }
            TextColor num = alive ? NamedTextColor.WHITE : NamedTextColor.GRAY;
            int[] values = {s.kills, s.deaths, s.assists};
            for (int i = 0; i < 3; i++) {
                String v = String.valueOf(values[i]);
                r.centred(STAT_CENTER[i], HudText.vanillaWidth(v) - 1).text(v, num);
            }
            int cash = cash(x, frozen);
            if (cash >= 0) r.rightAligned(MONEY_RIGHT, String.format("%,d", cash), num);
            rows.add(new Line(x.virtual() || skullHead ? null : x.uuid(), x.name(), r));
        }
        return rows;
    }

    /**
     * {@code <mode>   Round 7   [W] [L] [W] | [W] [/] [/]} in Pinch: the viewer's team's rounds (green / red), then a
     * light grey [/] for every round still needed before a team can win.
     */
    private Component footer(GameMatch m, TeamId first) {
        MatchFlow f = m.flow();
        net.kyori.adventure.key.Key pinch = net.kyori.adventure.key.Key.key("tactical", config.hud().bossbarFont());
        Component mode = MiniMessage.miniMessage().deserialize(m.rules().displayName());
        if (mode.color() == null) mode = mode.color(NamedTextColor.YELLOW);
        String round = f.isSuddenDeathRound() ? "Sudden Death" : "Round " + Math.max(1, f.round());
        TextComponent.Builder line = Component.text();
        line.append(mode.font(pinch)).append(Component.text("   " + round + "   ", NamedTextColor.GRAY).font(pinch));
        List<TeamId> winners = f.roundWinners();
        int half = m.rules().halftimeAfterRound();
        for (int i = 0; i < winners.size(); i++) {
            if (i > 0) line.append(Component.text(" ").font(pinch));
            if (i == half) line.append(ChatStyle.icon(HudGlyphs.ROUND_DIVIDER)).append(Component.text(" ").font(pinch));
            boolean won = winners.get(i) == first;
            line.append(ChatStyle.roundBox(won ? "W" : "L", won ? NamedTextColor.GREEN : NamedTextColor.RED));
        }
        int left = Math.max(0, m.rules().roundsToWin() - Math.max(f.scoreOf(TeamId.A), f.scoreOf(TeamId.B)));
        for (int i = 0; i < left; i++) {
            if (i > 0 || !winners.isEmpty()) line.append(Component.text(" ").font(pinch));
            line.append(ChatStyle.roundBox("/", NamedTextColor.GRAY));
        }
        return Component.text().append(Component.newline()).append(line.build()).append(Component.newline()).build();
    }

    static String plain(Component c) {
        return PlainTextComponentSerializer.plainText().serialize(c);
    }
}
