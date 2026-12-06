package dev.tactical.paper.hud;

import dev.tactical.engine.match.Participant;
import dev.tactical.engine.pack.PackBuilder;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.core.Service;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Name tags for match players, replacing the vanilla ones (hidden with a scoreboard team): text displays riding on
 * the player (so they move with them), billboard centre, no shadow, hidden by walls like any other text in the world.
 * <ul>
 *   <li>name in the team colour, seen by everyone but the player;</li>
 *   <li>above it the health bar (2 hearts per segment + the number), seen by teammates and by opponents who hurt
 *       the player this round ({@link DamageMemory});</li>
 *   <li>sneaking hides both; dead players have none.</li>
 * </ul>
 */
public final class NametagService implements Service, Listener {

    private static final String TEAM = "tactical_nametags";
    private static final Key HEALTH_FONT = Key.key("tactical", PackBuilder.HEALTH_FONT);

    private final Plugin plugin;
    private final MatchService matches;
    private final DamageMemory damage;
    private final Map<UUID, Tag> tags = new HashMap<>();
    /** Lobby name tags: [0] the top line (rank, title, name), [1] the line under it (level). */
    private final Map<UUID, TextDisplay[]> lobbyTags = new HashMap<>();
    private final Map<UUID, Component[]> lobbyShown = new HashMap<>();
    private BukkitTask task;

    /**
     * The two lobby name tag lines of a player ({@code [top, bottom]}), or null to keep the vanilla name tag. Set by
     * the profile service: rank + title icons and the name, and "Level N".
     */
    public static volatile java.util.function.Function<Player, Component[]> lobbyLines = p -> null;

    private static final class Tag {
        final TextDisplay name;
        final TextDisplay health;
        final TextDisplay bomb; // the bomb icon over the carrier's name, for their teammates
        Component nameText;
        Component healthText;
        boolean hidden;

        Tag(TextDisplay name, TextDisplay health, TextDisplay bomb) {
            this.name = name;
            this.health = health;
            this.bomb = bomb;
        }

        boolean valid() {
            return name.isValid() && health.isValid() && bomb.isValid();
        }

        void remove() {
            if (name.isValid()) name.remove();
            if (health.isValid()) health.remove();
            if (bomb.isValid()) bomb.remove();
        }
    }

    public NametagService(Plugin plugin, MatchService matches, DamageMemory damage) {
        this.plugin = plugin;
        this.matches = matches;
        this.damage = damage;
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getPluginManager().registerEvents(damage, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 2L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        HandlerList.unregisterAll(damage);
        for (Tag t : tags.values()) t.remove();
        tags.clear();
        for (TextDisplay[] l : lobbyTags.values()) for (TextDisplay d : l) if (d.isValid()) d.remove();
        lobbyTags.clear();
        lobbyShown.clear();
        var board = Bukkit.getScoreboardManager().getMainScoreboard();
        for (String n : new String[]{TEAM, TEAM_PREFIX + "a", TEAM_PREFIX + "b", TEAM_PREFIX + "lobby"}) {
            Team team = board.getTeam(n);
            if (team != null) team.unregister();
        }
    }

    /** Who carries the bomb in a match (set by the arena service). */
    private static volatile java.util.function.Function<GameMatch, java.util.Optional<UUID>> bombCarrier = m -> java.util.Optional.empty();

    public static void setBombCarrier(java.util.function.Function<GameMatch, java.util.Optional<UUID>> f) {
        bombCarrier = f;
    }

    public static java.util.Optional<UUID> carrierOf(GameMatch m) {
        return bombCarrier.apply(m);
    }

    private static final String TEAM_PREFIX = "tactical_";

    /**
     * One scoreboard team per match team: no vanilla name tags (ours are displays), the team's colour (it colours
     * the glow outline: teammates' glow and the Glowing effect on opponents), no pushing between players, and no
     * see-through invisible teammates (smoke = invisible).
     */
    private static Team scoreboardTeam(dev.tactical.engine.team.TeamId id) {
        var board = Bukkit.getScoreboardManager().getMainScoreboard();
        String n = TEAM_PREFIX + id.name().toLowerCase(java.util.Locale.ROOT);
        Team t = board.getTeam(n);
        if (t == null) {
            t = board.registerNewTeam(n);
            t.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER);
            t.setCanSeeFriendlyInvisibles(false);
            t.color(net.kyori.adventure.text.format.NamedTextColor.nearestTo(TeamStyle.color(id)));
        }
        if (t.getOption(Team.Option.COLLISION_RULE) != Team.OptionStatus.NEVER) {
            t.setOption(Team.Option.COLLISION_RULE, Team.OptionStatus.NEVER); // players never push each other
        }
        return t;
    }

    /** Everyone outside a match: no pushing either, vanilla name tags kept. */
    private static Team lobbyTeam() {
        var board = Bukkit.getScoreboardManager().getMainScoreboard();
        Team t = board.getTeam(TEAM_PREFIX + "lobby");
        if (t == null) {
            t = board.registerNewTeam(TEAM_PREFIX + "lobby");
            t.setOption(Team.Option.COLLISION_RULE, Team.OptionStatus.NEVER);
        }
        return t;
    }

    /** Entities besides players kept in a match team (look-alike mannequins: team glow colour, no vanilla tag). */
    private static final Map<String, dev.tactical.engine.team.TeamId> EXTRA_ENTRIES = new java.util.concurrent.ConcurrentHashMap<>();

    public static void addExtraEntry(dev.tactical.engine.team.TeamId team, String entry) {
        EXTRA_ENTRIES.put(entry, team);
        Team t = scoreboardTeam(team);
        if (!t.hasEntry(entry)) t.addEntry(entry);
    }

    public static void removeExtraEntry(dev.tactical.engine.team.TeamId team, String entry) {
        EXTRA_ENTRIES.remove(entry);
        Team t = scoreboardTeam(team);
        if (t.hasEntry(entry)) t.removeEntry(entry);
    }

    private void tick() {
        Team legacy = Bukkit.getScoreboardManager().getMainScoreboard().getTeam(TEAM);
        if (legacy != null) legacy.unregister(); // replaced by one team per match team
        Set<UUID> wanted = new HashSet<>();
        Set<String> inTeams = new HashSet<>();
        for (GameMatch match : matches.matches()) {
            for (MatchMember m : match.members()) {
                Player p = Bukkit.getPlayer(m.uuid());
                if (p == null || m.virtual()) continue;
                Team st = scoreboardTeam(m.team());
                if (!st.hasEntry(p.getName())) st.addEntry(p.getName());
                inTeams.add(p.getName());
                boolean alive = match.flow().participant(m.uuid()).map(Participant::active).orElse(false)
                        && p.getGameMode() != GameMode.SPECTATOR && !p.isDead();
                if (!alive) continue;
                wanted.add(p.getUniqueId());
                Tag tag = tags.get(p.getUniqueId());
                if (tag == null || !tag.valid() || !tag.name.getWorld().equals(p.getWorld())) {
                    if (tag != null) tag.remove();
                    tag = create(p);
                    tags.put(p.getUniqueId(), tag);
                }
                update(match, m, p, tag);
            }
        }
        Iterator<Map.Entry<UUID, Tag>> it = tags.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Tag> e = it.next();
            if (wanted.contains(e.getKey())) continue;
            e.getValue().remove();
            it.remove();
        }
        // players outside matches: the no-collision lobby team; their name tag is drawn by two text lines
        Team lobby = lobbyTeam();
        tickLobbyTags(inTeams);
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (inTeams.contains(p.getName())) {
                if (lobby.hasEntry(p.getName())) lobby.removeEntry(p.getName());
            } else if (!lobby.hasEntry(p.getName())) {
                lobby.addEntry(p.getName());
            }
        }
        // players no longer in a match get their vanilla name tag (and team-less look) back
        for (dev.tactical.engine.team.TeamId id : dev.tactical.engine.team.TeamId.values()) {
            Team st = scoreboardTeam(id);
            for (String entry : new HashSet<>(st.getEntries())) {
                if (!inTeams.contains(entry) && EXTRA_ENTRIES.get(entry) != id) st.removeEntry(entry);
            }
        }
    }

    /** Lobby players: two text lines over the head (hidden from themselves, empty while sneaking). */
    private void tickLobbyTags(Set<String> inMatch) {
        Set<UUID> keep = new HashSet<>();
        Team lobby = lobbyTeam();
        boolean custom = false;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (inMatch.contains(p.getName()) || p.getGameMode() == GameMode.SPECTATOR || p.isDead()) continue;
            Component[] lines = lobbyLines.apply(p);
            if (lines == null) continue;
            custom = true;
            keep.add(p.getUniqueId());
            TextDisplay[] d = lobbyTags.get(p.getUniqueId());
            if (d == null || !d[0].isValid() || !d[1].isValid() || !d[0].getWorld().equals(p.getWorld())) {
                if (d != null) for (TextDisplay x : d) if (x.isValid()) x.remove();
                d = new TextDisplay[]{display(p, 0.58f, Color.fromARGB(0x40000000)), display(p, 0.3f, Color.fromARGB(0x40000000))};
                for (TextDisplay x : d) {
                    x.setVisibleByDefault(true);
                    p.hideEntity(plugin, x); // never your own
                }
                lobbyTags.put(p.getUniqueId(), d);
                lobbyShown.remove(p.getUniqueId());
            }
            for (TextDisplay x : d) if (!p.getPassengers().contains(x)) p.addPassenger(x);
            Component[] want = p.isSneaking() ? new Component[]{Component.empty(), Component.empty()} : lines;
            Component[] had = lobbyShown.get(p.getUniqueId());
            if (had == null || !had[0].equals(want[0]) || !had[1].equals(want[1])) {
                d[0].text(want[0]);
                d[1].text(want[1]);
                d[0].setBackgroundColor(Color.fromARGB(p.isSneaking() ? 0 : 0x40000000));
                d[1].setBackgroundColor(Color.fromARGB(p.isSneaking() ? 0 : 0x40000000));
                lobbyShown.put(p.getUniqueId(), want);
            }
        }
        lobby.setOption(Team.Option.NAME_TAG_VISIBILITY, custom ? Team.OptionStatus.NEVER : Team.OptionStatus.ALWAYS);
        Iterator<Map.Entry<UUID, TextDisplay[]>> it = lobbyTags.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, TextDisplay[]> e = it.next();
            if (keep.contains(e.getKey())) continue;
            for (TextDisplay x : e.getValue()) if (x.isValid()) x.remove();
            lobbyShown.remove(e.getKey());
            it.remove();
        }
    }

    private Tag create(Player p) {
        TextDisplay name = display(p, 0.3f, Color.fromARGB(0x40000000));
        TextDisplay health = display(p, 0.58f, Color.fromARGB(0));
        TextDisplay bomb = display(p, 0.86f, Color.fromARGB(0));
        bomb.text(dev.tactical.paper.hud.ChatStyle.icon(dev.tactical.engine.pack.HudGlyphs.CHAT_BOMB_HUD)); // the boss bar's bomb icon
        return new Tag(name, health, bomb);
    }

    private TextDisplay display(Player p, float up, Color background) {
        TextDisplay d = p.getWorld().spawn(p.getLocation().add(0, 1.8, 0), TextDisplay.class, t -> {
            t.text(Component.empty());
            t.setBillboard(Display.Billboard.CENTER);
            t.setShadowed(false);
            t.setDefaultBackground(false);
            t.setBackgroundColor(background);
            t.setPersistent(false);
            t.setVisibleByDefault(false);
            t.setTransformation(new Transformation(new Vector3f(0, up, 0), new AxisAngle4f(), new Vector3f(1), new AxisAngle4f()));
        });
        p.addPassenger(d);
        return d;
    }

    private void update(GameMatch match, MatchMember m, Player owner, Tag tag) {
        for (TextDisplay d : new TextDisplay[]{tag.name, tag.health, tag.bomb}) {
            if (!owner.getPassengers().contains(d)) owner.addPassenger(d); // e.g. after a teleport dismounted it
        }
        boolean hide = owner.isSneaking();
        Component name = hide ? Component.empty() : Component.text(owner.getName(), TeamStyle.color(m.team()));
        Component health = hide ? Component.empty() : healthBar(owner);
        if (!name.equals(tag.nameText)) {
            tag.name.text(name);
            tag.nameText = name;
        }
        if (!health.equals(tag.healthText)) {
            tag.health.text(health);
            tag.healthText = health;
        }
        if (hide != tag.hidden) {
            tag.name.setBackgroundColor(hide ? Color.fromARGB(0) : Color.fromARGB(0x40000000));
            tag.hidden = hide;
        }
        boolean invisible = owner.hasPotionEffect(org.bukkit.potion.PotionEffectType.INVISIBILITY);
        boolean carrier = bombCarrier.apply(match).filter(owner.getUniqueId()::equals).isPresent();
        for (Player viewer : owner.getWorld().getPlayers()) {
            boolean self = viewer.equals(owner);
            // smoke hides name tags across its edge: both outside all smoke, or inside the same one
            // spectators see everyone, only the name tags of players inside a smoke are hidden from them
            boolean seen = !self && (viewer.getGameMode() == org.bukkit.GameMode.SPECTATOR
                    ? !dev.tactical.paper.item.ThrowableService.inSmoke(owner.getUniqueId())
                    : dev.tactical.paper.item.ThrowableService.sameSmoke(viewer.getUniqueId(), owner.getUniqueId())
                            || match.member(viewer.getUniqueId()).map(MatchMember::team).orElse(null) == m.team()); // teammates show through smoke
            // an invisible player (invisibility shot) has no name tag for opponents
            if (seen && invisible && viewer.getGameMode() != org.bukkit.GameMode.SPECTATOR
                    && match.member(viewer.getUniqueId()).map(MatchMember::team).orElse(null) != m.team()) {
                seen = false;
            }
            // mimic: opponents see the disguise's own name tag, never the real one
            if (dev.tactical.paper.item.Doubles.disguised(owner.getUniqueId())
                    && match.member(viewer.getUniqueId()).map(MatchMember::team).orElse(null) != m.team()) {
                seen = false;
            }
            show(viewer, tag.name, seen);
            boolean teammate = !self && match.member(viewer.getUniqueId()).map(MatchMember::team).orElse(null) == m.team();
            show(viewer, tag.bomb, carrier && teammate && !hide); // the bomb over the carrier, for their team
            show(viewer, tag.health, seen && damage.canSeeHealth(match, viewer.getUniqueId(), owner.getUniqueId())
                    && !dev.tactical.paper.item.TimedEffects.illusioned(viewer.getUniqueId())); // illusion: no health bars
        }
    }

    private void show(Player viewer, TextDisplay d, boolean visible) {
        if (visible && !viewer.canSee(d)) viewer.showEntity(plugin, d);
        else if (!visible && viewer.canSee(d)) viewer.hideEntity(plugin, d);
    }

    /** One 13x7 segment per 2 hearts (borders overlap by 1 px) and the health number ("6.5"), from the pack font. */
    /** Absorption segments are gold. */
    private static final net.kyori.adventure.text.format.TextColor ABSORPTION = net.kyori.adventure.text.format.TextColor.color(0xFFC94A);

    /**
     * Health (one segment per 2 hearts of max health, tinted with the latest effect's colour), then absorption to its
     * right (gold segments, 2 hearts each), then the total in hearts ("13.5") on a dark box built from digit glyphs.
     */
    static Component healthBar(Player p) {
        var attr = p.getAttribute(Attribute.MAX_HEALTH);
        double max = attr == null ? 20 : attr.getValue();
        int halves = (int) Math.ceil(Math.max(0, Math.min(p.getHealth(), max))); // half hearts
        int absorb = (int) Math.ceil(Math.max(0, p.getAbsorptionAmount()));
        int healthSegments = Math.max(1, (int) Math.ceil(max / 4.0));
        int absorbSegments = (int) Math.ceil(absorb / 4.0);
        Color effect = dev.tactical.paper.item.CustomEffects.effectColor(p);
        net.kyori.adventure.text.format.TextColor barColor = effect == null
                ? net.kyori.adventure.text.format.NamedTextColor.WHITE
                : net.kyori.adventure.text.format.TextColor.color(effect.asRGB());
        TextComponent.Builder out = Component.text();
        int drawn = 0;
        for (int i = 0; i < healthSegments; i++, drawn++) {
            if (drawn > 0) out.append(TextOffsets.space(-2)); // advance 14 -> 12: shared border
            out.append(segment(Math.max(0, Math.min(4, halves - 4 * i))).color(barColor));
        }
        for (int i = 0; i < absorbSegments; i++, drawn++) { // absorption to the right of the health
            out.append(TextOffsets.space(-2));
            out.append(segment(Math.max(0, Math.min(4, absorb - 4 * i))).color(ABSORPTION));
        }
        out.append(TextOffsets.space(-1)); // the number box right against the bar
        out.append(number(halves + absorb));
        return out.build().shadowColor(net.kyori.adventure.text.format.ShadowColor.none());
    }

    private static Component segment(int fill) {
        return Component.text(String.valueOf((char) (PackBuilder.HEALTH_SEGMENT + fill))).font(HEALTH_FONT);
    }

    /** "6.5" as glyphs on one dark box: background column, then each character followed by a background column. */
    private static Component number(int halfHearts) {
        String text = (halfHearts / 2) + "." + (halfHearts % 2 == 0 ? "0" : "5");
        StringBuilder glyphs = new StringBuilder().append(PackBuilder.HEALTH_BG);
        for (char c : text.toCharArray()) {
            glyphs.append(c == '.' ? PackBuilder.HEALTH_DOT : (char) (PackBuilder.HEALTH_DIGIT + (c - '0')));
            glyphs.append(PackBuilder.HEALTH_BG);
        }
        TextComponent.Builder b = Component.text();
        for (int i = 0; i < glyphs.length(); i++) {
            if (i > 0) b.append(TextOffsets.space(-1)); // glyph advance = width + 1: no gaps inside the box
            b.append(Component.text(String.valueOf(glyphs.charAt(i))).font(HEALTH_FONT));
        }
        return b.build().color(net.kyori.adventure.text.format.NamedTextColor.WHITE);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Tag t = tags.remove(e.getPlayer().getUniqueId());
        if (t != null) t.remove();
        damage.forget(e.getPlayer().getUniqueId());
    }
}
