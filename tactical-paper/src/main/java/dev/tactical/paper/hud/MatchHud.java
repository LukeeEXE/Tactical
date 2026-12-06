package dev.tactical.paper.hud;

import dev.tactical.engine.id.MatchId;
import dev.tactical.engine.match.MatchFlow;
import dev.tactical.engine.match.MatchFlowEvent;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.mode.ModeRules;
import dev.tactical.engine.state.MatchState;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchLifecycleHook;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.stats.MatchStats;
import dev.tactical.paper.stats.StatsTracker;
import dev.tactical.engine.pack.HudGlyphs;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Basic match HUD (the full resource-pack HUD with custom fonts arrives in Phase 5):
 * <ul>
 *   <li>Boss bar: {@code score  [alive heads]  alive | phase timer | alive  [alive heads]  score}, your team on the
 *       left, teams named by role and coloured by identity (red = started attacking, blue = started defending).
 *       The bar itself shows the remaining time of the current phase.</li>
 *   <li>Tab list names: a space after the head, then the name in the team colour.</li>
 *   <li>End of match: VICTORY/DEFEAT title, results in chat (K/D/A, damage, MVP), countdown back to the lobby.</li>
 * </ul>
 * One boss bar per team perspective per match; text is only re-sent when it changed.
 */
public final class MatchHud implements Service, Listener, MatchLifecycleHook {

    private final Plugin plugin;
    private final MatchService matches;
    private final StatsTracker stats;
    private final dev.tactical.paper.config.ConfigService config;
    private final HudText text;
    /** Per team perspective: [0] timer text, [1] heads/scores/timer panel, [2] bomb icon (see update()). */
    private final Map<MatchId, EnumMap<TeamId, BossBar[]>> bars = new HashMap<>();
    /** Per player: the content row (heads, health lines, scores, timer box). Opponents' health lines only show to a
     *  player who hurt them this round, so this row cannot be shared by a team. Replaces the team's bar [0]. */
    private final Map<MatchId, Map<UUID, BossBar>> rows = new HashMap<>();
    /** Per player: the boss bar lines under the content row (the time on the first, then kill feed rows). */
    private final Map<MatchId, Map<UUID, BossBar[]>> lines = new HashMap<>();
    private final KillFeed feed;
    private final Map<MatchId, Long> hudTicks = new HashMap<>();
    private final Map<MatchId, Long> bombFlashUntil = new HashMap<>();

    public MatchHud(Plugin plugin, MatchService matches, StatsTracker stats, dev.tactical.paper.config.ConfigService config, HudText text) {
        this.plugin = plugin;
        this.matches = matches;
        this.stats = stats;
        this.config = config;
        this.text = text;
        this.feed = new KillFeed(config, text);
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        matches.addHook(this);
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
        for (GameMatch m : matches.matches()) teardown(m);
    }

    @Override
    public CompletableFuture<Void> prepare(GameMatch match, MatchService.MatchRequest request) {
        EnumMap<TeamId, BossBar[]> perTeam = new EnumMap<>(TeamId.class);
        for (TeamId t : TeamId.values()) {
            perTeam.put(t, new BossBar[]{ // WHITE = invisible bar sprite (resource pack): only the names show
                    BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS),
                    BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS),
                    BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS)});
        }
        bars.put(match.id(), perTeam);
        rows.put(match.id(), new HashMap<>());
        lines.put(match.id(), new HashMap<>());
        for (Player p : match.onlinePlayers()) attach(match, p);
        int[] ticks = {0};
        match.flow().addTickable(f -> {
            hudTicks.put(match.id(), (long) ++ticks[0]);
            if (ticks[0] % 2 == 0) update(match);
        });
        match.bus().subscribe(dev.tactical.paper.match.MatchEvents.BombBeep.class, beep -> {
            bombFlashUntil.put(match.id(), hudTicks.getOrDefault(match.id(), 0L) + 3);
            update(match);
        });
        // Paused matches are not ticked by the engine, so the HUD also refreshes from the event stream.
        match.bus().subscribe(MatchFlowEvent.class, e -> {
            if (e instanceof MatchFlowEvent.PlayerEliminated el) {
                UUID killer = el.cause() == dev.tactical.engine.match.EliminationCause.KILLED ? el.killer() : null;
                String method = match.takeFeedMethod(el.victim()).orElse(
                        el.cause() == dev.tactical.engine.match.EliminationCause.OUT_OF_BOUNDS ? "void" : "generic");
                match.takeKillWeapon(el.victim()); // (the feed shows the kill method, not the weapon)
                feed.add(match, killer, el.victim(), method);
            }
            update(match);
            if (e instanceof MatchFlowEvent.MatchEnded end) showResults(match, end);
            if (e instanceof MatchFlowEvent.PlayerReconnected r) {
                Player p = Bukkit.getPlayer(r.player());
                if (p != null) attach(match, p);
            }
        });
        update(match);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void teardown(GameMatch match) {
        EnumMap<TeamId, BossBar[]> b = bars.remove(match.id());
        Map<UUID, BossBar> r = rows.remove(match.id());
        Map<UUID, BossBar[]> l = lines.remove(match.id());
        feed.clear(match);
        hudTicks.remove(match.id());
        bombFlashUntil.remove(match.id());
        for (MatchMember m : match.members()) {
            Player p = Bukkit.getPlayer(m.uuid());
            if (p == null) continue;
            if (b != null) b.values().forEach(trio -> { for (BossBar bar : trio) p.hideBossBar(bar); });
            if (r != null && r.get(m.uuid()) != null) p.hideBossBar(r.get(m.uuid()));
            if (l != null && l.get(m.uuid()) != null) for (BossBar bar : l.get(m.uuid())) p.hideBossBar(bar);
            p.playerListName(null);
        }
    }

    private void attach(GameMatch match, Player p) {
        MatchMember m = match.member(p.getUniqueId()).orElse(null);
        EnumMap<TeamId, BossBar[]> b = bars.get(match.id());
        if (m == null || b == null) return;
        b.values().forEach(trio -> { for (BossBar bar : trio) p.hideBossBar(bar); });
        BossBar row = rowOf(match, p.getUniqueId());
        BossBar[] below = linesOf(match, p.getUniqueId());
        p.hideBossBar(row);
        for (BossBar bar : below) p.hideBossBar(bar);
        p.showBossBar(row); // shown first = drawn on top
        for (BossBar bar : below) p.showBossBar(bar); // then the time line and the kill feed lines, in order
        p.playerListName(Component.text(" ").append(Component.text(p.getName(), TeamStyle.color(m.team()))));
    }

    private BossBar rowOf(GameMatch match, UUID player) {
        return rows.computeIfAbsent(match.id(), k -> new HashMap<>()).computeIfAbsent(player,
                k -> BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS));
    }

    /** A player's minimap line (set by the minimap service): moved to the top-left by the pack's text shader. */
    public static volatile java.util.function.BiFunction<GameMatch, UUID, Component> minimap = (m, id) -> Component.empty();

    /**
     * The lines under a player's content row: [0] the time, [1] the kill feed (lifted onto the top line by the pack),
     * [2] the minimap (the fourth line: the shader moves it to the top-left corner).
     */
    private BossBar[] linesOf(GameMatch match, UUID player) {
        return lines.computeIfAbsent(match.id(), k -> new HashMap<>()).computeIfAbsent(player, k -> {
            BossBar[] out = new BossBar[3];
            for (int i = 0; i < out.length; i++) out[i] = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS);
            return out;
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Heads.remember(e.getPlayer());
        matches.matchOf(e.getPlayer().getUniqueId()).ifPresent(m -> attach(m, e.getPlayer()));
    }

    // ------------------------------------------------------------------ boss bar
    /** Same yellow as the timer bar segments. */
    static final TextColor TIME_YELLOW = TextColor.color(0xFFFF00);
    private static final TextColor BOMB_DIM = TextColor.color(0x707070);
    private static final TextColor HEALTH_LOW = TextColor.color(0xE03C3C);
    /** Below this many health points (5 hearts) a player's line turns red. */
    private static final double LOW_HEALTH = 10.0;

    /**
     * Three boss bars per team perspective, all with the invisible WHITE bar sprite:
     * <ol>
     *   <li>the content row at the top of the screen, sized to the 8 px inline player heads (the client draws them
     *       at a fixed size): [team strip + health lines] [score] [timer box + timer line] [score] [team strip].
     *       Every section reserves a fixed width, so heads and scores never move;</li>
     *   <li>the time, moved UP one boss-bar row onto its box; drawn after the box, so on top of it, and centred on the
     *       screen by the client;</li>
     *   <li>the large bomb icon while the bomb is planted (flashes with every beep), empty otherwise.</li>
     * </ol>
     * Boxes and strip cover rows -2..7 (heads -1..6), the 1 px lines row 8. No text shadows.
     */
    private void update(GameMatch match) {
        EnumMap<TeamId, BossBar[]> b = bars.get(match.id());
        if (b == null) return;
        MatchFlow f = match.flow();
        HudConfig h = config.hud();
        Timer timer = timer(f);
        // The colon is pinned to the screen centre (the timer box's middle pixel): the digits are laid out around it,
        // so the time never shifts when digit widths change ('1' is narrower).
        int beforeColon = width(timer.plain().substring(0, timer.plain().indexOf(':')));
        int all = width(timer.plain());
        Component time = Component.text().append(TextOffsets.space(-beforeColon))
                .append(HudText.ttf(h.bossbarFont(), h.bossbarTextOffsetY() - h.rowSpacing(), timer.text()))
                .append(TextOffsets.space(beforeColon - all)).build();
        var progress0 = arenas == null ? java.util.Optional.<dev.tactical.paper.arena.BombController.Progress>empty()
                : arenas.arena(match.id()).flatMap(a -> a.bomb().progress());
        float progress = f.stateDurationTicks() <= 0 ? 1f
                : Math.max(0f, Math.min(1f, f.stateTicksRemaining() / (float) f.stateDurationTicks()));
        int gap = h.sectionGap();
        Component timerSlot = timerSlot(progress, f.stateDurationTicks() > 0 && !f.isPaused());
        Component bomb = bombIcon(match);
        Component phase = phaseWidget(f, progress);
        Component feedLine = feed.line(feed.rows(match));
        for (TeamId viewer : TeamId.values()) {
            // Under the timer: the plant/defuse progress for the team doing it, otherwise the bomb icon (if planted).
            var mine = progress0.filter(p -> p.team() == viewer);
            Component under = mine.isPresent() ? progressWidget(mine.get()) : phase != null ? phase : bomb;
            Component textRow = Component.text().append(time).append(under).build().shadowColor(ShadowColor.none());
            Component ownStrip = strip(match, viewer, true, null); // teammates' health always shows
            Component ownStripNoHealth = null; // for players under an illusion: no health lines
            for (MatchMember member : match.members()) {
                if (member.team() != viewer || member.virtual() || Bukkit.getPlayer(member.uuid()) == null) continue;
                boolean illusion = dev.tactical.paper.item.TimedEffects.illusioned(member.uuid());
                if (illusion && ownStripNoHealth == null) ownStripNoHealth = strip(match, viewer, true, NO_HEALTH);
                Component row = Component.text()
                        .append(illusion ? ownStripNoHealth : ownStrip).append(TextOffsets.space(gap))
                        .append(scoreBox(f, viewer)).append(TextOffsets.space(gap))
                        .append(timerSlot).append(TextOffsets.space(gap))
                        .append(scoreBox(f, viewer.other())).append(TextOffsets.space(gap))
                        .append(strip(match, viewer.other(), false, illusion ? NO_HEALTH : member.uuid()))
                        .build()
                        .shadowColor(ShadowColor.none());
                Player viewerPlayer = Bukkit.getPlayer(member.uuid());
                boolean showFeed = viewerPlayer != null && KillFeed.wantsScreen(viewerPlayer);
                BossBar bar = rowOf(match, member.uuid());
                if (!row.equals(bar.name())) bar.name(row);
                BossBar[] below = linesOf(match, member.uuid());
                if (!textRow.equals(below[0].name())) below[0].name(textRow);
                Component feedName = showFeed ? feedLine : Component.empty();
                if (!feedName.equals(below[1].name())) below[1].name(feedName);
                Component mini = minimap.apply(match, member.uuid());
                if (!mini.equals(below[2].name())) below[2].name(mini);
            }
        }
    }

    /** Width of the timer box: "00:00" (widest digits, so the box never changes) plus padding. */
    private int timerBoxWidth() {
        HudConfig h = config.hud();
        if (h.timerSlotWidth() > 0) return h.timerSlotWidth();
        return Math.max(1, width("00:00") - 1) + 2 * h.panelPadding(); // Pinch advance = ink + 1
    }

    /** The timer box and, under it, a white 1 px line as wide as the box showing the time left. */
    private Component timerSlot(float progress, boolean showLine) {
        int box = timerBoxWidth();
        TextComponent.Builder b = Component.text().append(HudShapes.rect(HudGlyphs.BAR_BOX, box, "hud_bossbar", NamedTextColor.BLACK));
        if (showLine) {
            b.append(TextOffsets.space(-box)).append(line(box, progress, NamedTextColor.WHITE));
        }
        return b.build();
    }

    /** 1 px line of {@code width}: the first {@code fraction} in {@code color}, the rest dark. Advance = width. */
    private static Component line(int width, double fraction, TextColor color) {
        int filled = Math.max(0, Math.min(width, (int) Math.ceil(fraction * width)));
        TextComponent.Builder line = Component.text();
        if (filled > 0) line.append(HudShapes.rect(HudGlyphs.TIME_FILL, filled, "hud_bossbar", color));
        if (width - filled > 0) line.append(HudShapes.rect(HudGlyphs.TIME_EMPTY, width - filled, "hud_bossbar", NamedTextColor.BLACK));
        return line.build();
    }

    private int width(String s) {
        int w = text.ttfWidth(config.hud().bossbarFont(), s);
        return w == 0 ? HudText.vanillaWidth(s) : w;
    }

    /** White score in Pinch centred in a dark box as tall as the team strip. */
    private Component scoreBox(MatchFlow f, TeamId team) {
        HudConfig h = config.hud();
        String value = String.valueOf(f.scoreOf(team));
        int advance = width(value);
        int ink = Math.max(1, advance - 1);
        int box = HudGlyphs.BAR_BOX.height(); // square, as tall as the strip
        int left = (box - ink) / 2;
        Component score = HudText.ttf(h.bossbarFont(), h.scoreOffsetY(), Component.text(value, NamedTextColor.WHITE));
        return Component.text()
                .append(HudShapes.rect(HudGlyphs.BAR_BOX, box, "hud_bossbar", NamedTextColor.BLACK))
                .append(TextOffsets.space(-box + left)).append(score).append(TextOffsets.space(box - left - advance))
                .build();
    }

    /** Space reserved for one team's strip: a full team, so both sides are equally wide. */
    private int stripSlot(GameMatch match) {
        return stripWidth(match.rules().teamSize()) + HudGlyphs.STRIP_POINT;
    }

    private int stripWidth(int players) {
        HudConfig h = config.hud();
        return 2 * h.stripPadding() + (Math.max(1, players) - 1) * h.headSlot() + 8;
    }

    /**
     * One translucent team-coloured rectangle around the team's heads (a skull when dead), sized for the players the
     * team actually has and placed against the centre of the screen within the team's fixed space. Under every living
     * player a 1 px line as wide as the head shows their health in % of their maximum (absorption ignored): white,
     * red below 5 hearts.
     */
    /** As {@code healthViewer}: no health line at all (illusion). */
    private static final UUID NO_HEALTH = new UUID(0, 0);

    /** {@code healthViewer}: only show health lines this player may see (opponents they hurt); null = all. */
    private Component strip(GameMatch match, TeamId team, boolean leftSide, UUID healthViewer) {
        HudConfig h = config.hud();
        List<MatchMember> members = new ArrayList<>();
        for (MatchMember m : match.members()) if (m.team() == team && members.size() < match.rules().teamSize()) members.add(m);
        int slot = stripSlot(match);
        int point = HudGlyphs.STRIP_POINT;
        int width = stripWidth(members.size()) + point; // pointed on the outer end, where nothing is next to it
        int lead = leftSide ? slot - width : 0;
        int headsStart = (leftSide ? point : 0) + h.stripPadding();
        Key font = Key.key("tactical", "hud_bossbar");
        TextComponent.Builder row = Component.text().append(TextOffsets.space(lead))
                .append(HudShapes.rect(leftSide ? HudGlyphs.STRIP_POINT_LEFT : HudGlyphs.STRIP_POINT_RIGHT, width, "hud_bossbar", TeamStyle.color(team)))
                .append(TextOffsets.space(-width + headsStart));
        int used = headsStart;
        for (int i = 0; i < members.size(); i++) {
            MatchMember m = members.get(i);
            boolean active = match.flow().participant(m.uuid()).map(Participant::active).orElse(false);
            int iconAdvance;
            if (!active) {
                row.append(Component.text(String.valueOf(HudGlyphs.BAR_SKULL)).font(font).color(NamedTextColor.WHITE));
                iconAdvance = 9;
            } else {
                if (healthViewer != NO_HEALTH && (healthViewer == null || DamageMemory.get() == null
                        || DamageMemory.get().canSeeHealth(match, healthViewer, m.uuid()))) {
                    row.append(healthLine(m)).append(TextOffsets.space(-8)); // under the head, zero advance
                }
                if (m.virtual()) { // test players: a 5 px dot centred in the 8 px head cell
                    row.append(TextOffsets.space(2)).append(Component.text("o", NamedTextColor.WHITE));
                    iconAdvance = 2 + 6;
                } else {
                    row.append(Heads.text(m.uuid(), m.name()));
                    iconAdvance = h.headAdvance();
                }
            }
            int step = i < members.size() - 1 ? h.headSlot() : 8;
            row.append(TextOffsets.space(step - iconAdvance));
            used += step;
        }
        row.append(TextOffsets.space(width - used + (slot - width - lead))); // ends exactly at the slot's edge
        return row.build();
    }

    /** 8 px health line: health / max health (absorption does not count), red below 5 hearts. */
    private static Component healthLine(MatchMember m) {
        Player p = Bukkit.getPlayer(m.uuid());
        double health = 20, max = 20;
        if (p != null) {
            health = p.getHealth();
            var attr = p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
            max = attr == null ? 20 : attr.getValue();
        }
        return line(8, max <= 0 ? 0 : health / max, health < LOW_HEALTH ? HEALTH_LOW : NamedTextColor.WHITE);
    }

    /** Bomb icon (24 px, 4 px under the timer line) while planted: bright on every beep, dim in between. Zero advance. */
    private Component bombIcon(GameMatch match) {
        if (match.state() != MatchState.BOMB_PLANTED) return Component.empty();
        long now = hudTicks.getOrDefault(match.id(), 0L);
        boolean flash = now <= bombFlashUntil.getOrDefault(match.id(), -1L);
        Component icon = Component.text(String.valueOf(HudGlyphs.BAR_BOMB)).font(Key.key("tactical", "hud_bossbar"))
                .color(flash ? NamedTextColor.WHITE : BOMB_DIM);
        return HudShapes.centred(icon, 25);
    }

    private static final int PROGRESS_WIDTH = HudShapes.PROGRESS_SEGMENTS * HudGlyphs.PLANT_SEGMENT; // 40 px

    /**
     * "PLANTING" / "DEFUSING" in white Pinch over a white bar (20 segments, fills pixel by pixel) on a dark box, where
     * the bomb icon is; defusing marks the checkpoint with a grey line. Zero advance, centred.
     */
    private Component progressWidget(dev.tactical.paper.arena.BombController.Progress p) {
        return barWidget(p.defusing() ? "DEFUSING" : "PLANTING", p.fraction(), p.checkpoint());
    }

    /**
     * The buy phase and the seconds before a round goes live, in the plant widget's box: just "BUY PHASE" /
     * "ROUND 3" (sudden death: "SUDDEN DEATH"), no bar. Null in any other phase.
     */
    private Component phaseWidget(MatchFlow f, float timeLeft) {
        if (f.state() == MatchState.BUY_PHASE) return labelWidget("BUY PHASE");
        if (f.state() == MatchState.ROUND_STARTING) return labelWidget(f.suddenDeath() ? "SUDDEN DEATH" : "ROUND " + f.round());
        return null;
    }

    /** A label in white Pinch on the plant widget's dark box (sized to the label). Zero advance, centred. */
    private Component labelWidget(String label) {
        int labelWidth = width(label);
        int box = labelWidth + 12;
        return Component.text()
                .append(HudShapes.centred(HudShapes.rect(HudGlyphs.PROGRESS_BOX, box, "hud_bossbar", NamedTextColor.BLACK), box))
                .append(HudShapes.centred(HudText.ttf(config.hud().bossbarFont(), -4, Component.text(label, NamedTextColor.WHITE)), labelWidth))
                .build();
    }

    /** A label in white Pinch over a white 20-segment bar ({@code fraction} filled) on a dark box. Zero advance, centred. */
    private Component barWidget(String label, double fraction, double checkpoint) {
        HudConfig h = config.hud();
        Key font = Key.key("tactical", "hud_bossbar");
        int seg = HudGlyphs.PLANT_SEGMENT;
        int px = (int) Math.round(Math.max(0, Math.min(1, fraction)) * PROGRESS_WIDTH);
        TextComponent.Builder bar = Component.text();
        for (int i = 0; i < HudShapes.PROGRESS_SEGMENTS; i++) {
            int in = Math.max(0, Math.min(seg, px - i * seg));
            char c = in >= seg ? HudGlyphs.PLANT_FULL : in > 0 ? HudGlyphs.PLANT_HALF : HudGlyphs.PLANT_EMPTY;
            bar.append(Component.text(String.valueOf(c)).font(font)).append(TextOffsets.space(-1)); // advance 2 + 1
        }
        int labelWidth = width(label);
        int box = Math.max(PROGRESS_WIDTH, labelWidth) + 12;
        TextComponent.Builder w = Component.text()
                .append(HudShapes.centred(HudShapes.rect(HudGlyphs.PROGRESS_BOX, box, "hud_bossbar", NamedTextColor.BLACK), box))
                .append(HudShapes.centred(HudText.ttf(h.bossbarFont(), -4, Component.text(label, NamedTextColor.WHITE)), labelWidth))
                .append(HudShapes.centred(bar.build().color(NamedTextColor.WHITE), PROGRESS_WIDTH));
        if (checkpoint > 0) {
            int mx = -PROGRESS_WIDTH / 2 + (int) Math.round(checkpoint * PROGRESS_WIDTH);
            // grey halfway (checkpoint) line, 1 px above and below the bar
            w.append(TextOffsets.space(mx)).append(Component.text(String.valueOf(HudGlyphs.PLANT_MARK)).font(font).color(NamedTextColor.WHITE))
                    .append(TextOffsets.space(-mx - 2)); // marker advance 1 + 1
        }
        return w.build();
    }

    private dev.tactical.paper.arena.ArenaService arenas;

    /** Bomb state for the plant/defuse widget (set once the arena service exists). */
    public void setArenas(dev.tactical.paper.arena.ArenaService arenas) {
        this.arenas = arenas;
    }

    private record Timer(Component text, String plain) {
    }

    /** Red once less than this is left to plant (live round) or until the bomb explodes. */
    private static final int URGENT_TICKS = 20 * ModeRules.TICKS_PER_SECOND;

    /** Only the time ("00:18"): white, red in the last 20 seconds of a live round or of a planted bomb. */
    private static Timer timer(MatchFlow f) {
        String time = clock(f.stateTicksRemaining());
        boolean urgent = (f.state() == MatchState.ROUND_LIVE || f.state() == MatchState.BOMB_PLANTED)
                && f.stateTicksRemaining() < URGENT_TICKS;
        return new Timer(Component.text(time, urgent ? NamedTextColor.RED : NamedTextColor.WHITE), time);
    }

    private static String clock(int ticks) {
        int s = (Math.max(0, ticks) + ModeRules.TICKS_PER_SECOND - 1) / ModeRules.TICKS_PER_SECOND;
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    // ------------------------------------------------------------------ results

    // Results layout (chat is 320 px wide at the default chat width).
    private static final int CHAT_WIDTH = 320;
    private static final int DOTS_END = 146;
    private static final int[] STAT_RIGHT = {166, 192, 218, 252, 296}; // K, D, A, K/D, damage (number right edges)

    private void showResults(GameMatch match, MatchFlowEvent.MatchEnded end) {
        MatchFlow f = match.flow();
        Map<UUID, MatchStats> st = stats.stats(match.id());
        UUID mvp = null;
        double best = -1;
        if (end.winner() != null) {
            for (MatchMember m : match.members()) {
                MatchStats s = st.get(m.uuid());
                if (m.team() == end.winner() && s != null && s.score() > best) {
                    best = s.score();
                    mvp = m.uuid();
                }
            }
        }
        List<Component> lines = new ArrayList<>();
        lines.add(separator());
        Component headline;
        int headlineWidth;
        if (end.winner() != null) {
            String words = " " + TeamStyle.roleName(f.sideOf(end.winner())) + " won the match!";
            headline = Component.text().append(ChatStyle.teamIcon(end.winner()))
                    .append(Component.text(words, TeamStyle.color(end.winner()))).build();
            headlineWidth = ChatStyle.advance(HudGlyphs.CHAT_TEAM) + HudText.vanillaWidth(words);
        } else {
            String words = "The match ended without a winner";
            headline = Component.text(words, NamedTextColor.RED);
            headlineWidth = HudText.vanillaWidth(words);
        }
        lines.add(Component.text().append(TextOffsets.space(Math.max(0, (CHAT_WIDTH - headlineWidth) / 2))).append(headline).build());
        if (!f.roundWinners().isEmpty()) {
            lines.add(Component.empty());
            for (TeamId team : end.winner() == null ? List.of(TeamId.A, TeamId.B) : List.of(end.winner(), end.winner().other())) {
                lines.add(roundHistory(match, team));
            }
        }
        for (TeamId team : end.winner() == null ? List.of(TeamId.A, TeamId.B) : List.of(end.winner(), end.winner().other())) {
            lines.add(Component.empty());
            lines.add(teamHeader(match, team, team == end.winner()));
            List<MatchMember> members = new ArrayList<>(match.members().stream().filter(m -> m.team() == team).toList());
            members.sort(Comparator.comparingDouble((MatchMember m) -> st.getOrDefault(m.uuid(), new MatchStats()).score()).reversed());
            int rank = 1;
            for (MatchMember m : members) lines.add(playerRow(match, m, rank++, st.getOrDefault(m.uuid(), new MatchStats()), m.uuid().equals(mvp)));
        }
        lines.add(separator());
        int postgameSecs = match.rules().postgameTicks() / ModeRules.TICKS_PER_SECOND;
        lines.add(ChatStyle.line(HudGlyphs.CHAT_WARNING, NamedTextColor.GRAY, Component.text("Returning to the lobby in " + postgameSecs + "s.", NamedTextColor.GRAY)));

        for (Player p : match.onlinePlayers()) {
            for (Component l : lines) p.sendMessage(l);
            MatchMember me = match.member(p.getUniqueId()).orElse(null);
            if (end.winner() == null || me == null) continue;
            boolean won = me.team() == end.winner();
            p.showTitle(Title.title(
                    Component.text(won ? "VICTORY" : "DEFEAT", won ? NamedTextColor.GOLD : NamedTextColor.RED).decorate(TextDecoration.BOLD),
                    Component.empty(),
                    Title.Times.times(Duration.ofMillis(300), Duration.ofSeconds(Math.max(3, postgameSecs - 1)), Duration.ofMillis(700))));
            p.playSound(p.getLocation(), won ? Sound.UI_TOAST_CHALLENGE_COMPLETE : Sound.ENTITY_WITHER_DEATH, 0.8f, won ? 1f : 1.4f);
        }
    }

    /**
     * {@code [shield] [W] [L] [W] | [W] ... | [W]}: one box per round from this team's point of view, with a divider
     * after the first half and before the sudden-death round.
     */
    static Component roundHistory(GameMatch match, TeamId team) {
        List<TeamId> winners = match.flow().roundWinners();
        int half = match.rules().halftimeAfterRound();
        int regular = 2 * match.rules().suddenDeathAt();
        TextComponent.Builder b = Component.text();
        b.append(Component.text("[", NamedTextColor.WHITE))
                .append(ChatStyle.icon(HudGlyphs.CHAT_TEAM).color(TeamStyle.color(team))) // grey icon tinted by team colour
                .append(Component.text("]", NamedTextColor.WHITE));
        for (int i = 0; i < winners.size(); i++) {
            int round = i + 1;
            if (round == half + 1 || (round == regular + 1 && round > half + 1)) {
                b.append(Component.text(" ")).append(ChatStyle.icon(HudGlyphs.ROUND_DIVIDER));
            }
            boolean won = winners.get(i) == team;
            b.append(Component.text(" ")).append(ChatStyle.roundBox(won ? "W" : "L", won ? NamedTextColor.GREEN : NamedTextColor.RED));
        }
        return b.build();
    }

    private static Component separator() {
        return Component.text(" ".repeat(CHAT_WIDTH / 4 - 1), NamedTextColor.GRAY).decorate(TextDecoration.STRIKETHROUGH);
    }

    /** {@code [shield] Attackers  (WINNER)} with the stat column legend on the right. */
    private Component teamHeader(GameMatch match, TeamId team, boolean winner) {
        TextComponent.Builder b = Component.text();
        String name = TeamStyle.roleName(match.flow().sideOf(team));
        b.append(Component.text("[", NamedTextColor.WHITE))
                .append(ChatStyle.teamIcon(team))
                .append(Component.text("] ", NamedTextColor.WHITE))
                .append(Component.text(name, TeamStyle.color(team)).decorate(TextDecoration.BOLD));
        int x = HudText.vanillaWidth("[") + ChatStyle.advance(HudGlyphs.CHAT_TEAM) + HudText.vanillaWidth("] ") + HudText.vanillaWidth(name) + name.length(); // bold = +1 px/char
        if (winner) {
            b.append(Component.text("  WINNER", NamedTextColor.GOLD));
            x += HudText.vanillaWidth("  WINNER");
        }
        char[] icons = {HudGlyphs.STAT_KILLS, HudGlyphs.STAT_DEATHS, HudGlyphs.STAT_ASSISTS, HudGlyphs.STAT_KDR, HudGlyphs.STAT_DAMAGE};
        for (int i = 0; i < icons.length; i++) {
            int target = STAT_RIGHT[i] + 1; // icon sits right after the numbers
            b.append(TextOffsets.space(Math.max(1, target - x))).append(ChatStyle.icon(icons[i]));
            x = Math.max(x + 1, target) + ChatStyle.advance(icons[i]);
        }
        return b.build();
    }

    /** {@code -> 1. <head> Name ........  5 <k>  2 <d>  1 <a>  2.50 <kd>  596 <dmg>} */
    private Component playerRow(GameMatch match, MatchMember m, int rank, MatchStats s, boolean mvp) {
        HudConfig h = config.hud();
        TextColor color = TeamStyle.color(m.team());
        TextComponent.Builder b = Component.text();
        int x = 0;
        b.append(TextOffsets.space(6)).append(ChatStyle.icon(HudGlyphs.CHAT_ARROW));
        x += 6 + ChatStyle.advance(HudGlyphs.CHAT_ARROW);
        String r = " " + rank + ". ";
        b.append(Component.text(r, NamedTextColor.GRAY));
        x += HudText.vanillaWidth(r);
        if (m.virtual()) {
            b.append(Component.text("\u25CF", color));
            x += 6;
        } else {
            b.append(Heads.text(m.uuid(), m.name()));
            x += h.headAdvance();
        }
        b.append(Component.text(" " + m.name(), color));
        x += HudText.vanillaWidth(" " + m.name());
        if (mvp) {
            b.append(Component.text(" MVP", NamedTextColor.GOLD));
            x += HudText.vanillaWidth(" MVP");
        }
        // dotted leader up to the stat columns
        b.append(Component.text(" ", NamedTextColor.DARK_GRAY));
        x += 4;
        int dots = Math.max(0, (DOTS_END - x) / 2);
        if (dots > 0) b.append(Component.text(".".repeat(dots), NamedTextColor.DARK_GRAY));
        x += dots * 2;
        String kd = String.format(Locale.ROOT, "%.2f", s.kills / (double) Math.max(1, s.deaths));
        String[] values = {String.valueOf(s.kills), String.valueOf(s.deaths), String.valueOf(s.assists), kd, String.valueOf(Math.round(s.damage))};
        char[] icons = {HudGlyphs.STAT_KILLS, HudGlyphs.STAT_DEATHS, HudGlyphs.STAT_ASSISTS, HudGlyphs.STAT_KDR, HudGlyphs.STAT_DAMAGE};
        for (int i = 0; i < values.length; i++) {
            int w = HudText.vanillaWidth(values[i]);
            int pad = Math.max(2, STAT_RIGHT[i] - w - x);
            b.append(TextOffsets.space(pad)).append(Component.text(values[i], NamedTextColor.WHITE));
            b.append(TextOffsets.space(1)).append(ChatStyle.icon(icons[i]));
            x += pad + w + 1 + ChatStyle.advance(icons[i]);
        }
        return b.build();
    }
}
