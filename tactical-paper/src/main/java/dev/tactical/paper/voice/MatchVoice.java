package dev.tactical.paper.voice;

import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.JoinGroupEvent;
import de.maxhenkel.voicechat.api.events.LeaveGroupEvent;
import de.maxhenkel.voicechat.api.events.PlayerConnectedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import dev.tactical.engine.id.MatchId;
import dev.tactical.engine.state.MatchState;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchLifecycleHook;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.security.SecureRandom;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

/**
 * Team voice with Simple Voice Chat (optional plugin, architecture §1.3). There is no proximity voice at all: a
 * player who is not in one of the groups (lobby, between matches) is not heard by anyone. Each team of each match has its own
 * hidden, password-protected ISOLATED group: teammates hear each other wherever they are, nobody else hears them,
 * and they hear nobody else. When the match ends everyone in it shares one group (game voice) for the results.
 * Players cannot join or leave these groups themselves; reconnecting players are put back. Loaded only when the
 * voicechat plugin is installed; nothing voice-related is recorded.
 */
public final class MatchVoice implements VoicechatPlugin, MatchLifecycleHook {

    private final Plugin plugin;
    private final MatchService matches;
    private volatile VoicechatServerApi api;
    private final Map<MatchId, EnumMap<TeamId, Group>> teamGroups = new ConcurrentHashMap<>();
    private final Map<MatchId, Group> gameGroups = new ConcurrentHashMap<>();
    /** Players this service put in a group (to take them out again once they leave the match). */
    private final Set<UUID> assigned = ConcurrentHashMap.newKeySet();
    /** Set while this service moves players between groups (its own joins / leaves are not cancelled). */
    private static final ThreadLocal<Boolean> MOVING = ThreadLocal.withInitial(() -> false);
    private static final SecureRandom RANDOM = new SecureRandom();
    private BukkitTask task;

    /** (listener, speaker): the listener ignores the speaker, so never hears them. */
    private final java.util.function.BiPredicate<UUID, UUID> ignores;

    public MatchVoice(Plugin plugin, MatchService matches, java.util.function.BiPredicate<UUID, UUID> ignores) {
        this.plugin = plugin;
        this.matches = matches;
        this.ignores = ignores;
    }

    /** Speech-to-text moderation, once its model has loaded (null: off or not installed). */
    private volatile VoiceModeration voiceModeration;
    /** Muted speakers already told (when), so the notice is not sent for every voice frame. */
    private final java.util.Map<UUID, Long> mutedNotice = new ConcurrentHashMap<>();

    /** Microphone muted, as last reported by each player's mod (channel {@code voicechat:client_state}). */
    private final Set<UUID> muted = ConcurrentHashMap.newKeySet();
    private static final String CLIENT_STATE = "voicechat:client_state";

    /** Registers with Simple Voice Chat; false when its service is not there. */
    public boolean enable() {
        BukkitVoicechatService service = Bukkit.getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) return false;
        service.registerPlugin(this);
        // The mod reports "muted, disabled" (two booleans) on this channel; versions that only send "disabled" (one byte)
        // never show the muted icon. The voice chat plugin keeps receiving it too.
        try {
            Bukkit.getMessenger().registerIncomingPluginChannel(plugin, CLIENT_STATE, (channel, player, data) -> {
                if (data.length >= 2) {
                    if (data[0] != 0) muted.add(player.getUniqueId());
                    else muted.remove(player.getUniqueId());
                }
            });
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "[voice] cannot read voice chat client states (no muted icons)", ex);
        }
        dev.tactical.paper.hud.TabListService.voiceIcon = this::stateIcon;
        // the speech model takes a few seconds to load: off the main thread
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> dev.tactical.paper.moderation.ModerationService.get()
                .flatMap(m -> VoiceModeration.load(plugin, m)).ifPresent(v -> {
                    v.setApi(api);
                    voiceModeration = v;
                    dev.tactical.paper.moderation.ModerationService.voiceModerated = true;
                }));
        matches.addHook(this);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::sync, 40L, 40L);
        return true;
    }

    /** Tab-list icon for a player's voice state: no voice chat (or not connected), voice off, muted; null when fine. */
    private Character stateIcon(UUID id) {
        VoicechatServerApi a = api;
        if (a == null) return null;
        VoicechatConnection c = a.getConnectionOf(id);
        if (c == null || !c.isInstalled() || !c.isConnected()) return dev.tactical.engine.pack.PackBuilder.VOICE_MISSING;
        if (c.isDisabled()) return dev.tactical.engine.pack.PackBuilder.VOICE_OFF;
        if (muted.contains(id)) return dev.tactical.engine.pack.PackBuilder.VOICE_MUTED;
        return null;
    }

    public void disable() {
        dev.tactical.paper.hud.TabListService.voiceIcon = id -> null;
        VoiceModeration vm = voiceModeration;
        if (vm != null) vm.shutdown();
        voiceModeration = null;
        dev.tactical.paper.moderation.ModerationService.voiceModerated = false;
        try {
            Bukkit.getMessenger().unregisterIncomingPluginChannel(plugin, CLIENT_STATE);
        } catch (RuntimeException ignored) {
            // not registered
        }
        if (task != null) task.cancel();
        for (GameMatch m : matches.matches()) teardown(m);
    }

    @Override
    public String getPluginId() {
        return "tactical";
    }

    @Override
    public void registerEvents(EventRegistration events) {
        events.registerEvent(VoicechatServerStartedEvent.class, e -> {
            api = e.getVoicechat();
            VoiceModeration vm = voiceModeration;
            if (vm != null) vm.setApi(api);
        });
        events.registerEvent(JoinGroupEvent.class, this::onJoinGroup);
        events.registerEvent(LeaveGroupEvent.class, this::onLeaveGroup);
        events.registerEvent(PlayerConnectedEvent.class, e -> Bukkit.getScheduler().runTask(plugin, this::sync));
        // no proximity voice anywhere: the voice chat is only used for the match groups
        events.registerEvent(de.maxhenkel.voicechat.api.events.MicrophonePacketEvent.class, e -> {
            VoicechatConnection sender = e.getSenderConnection();
            if (sender == null || sender.getGroup() == null) {
                e.cancel();
                return;
            }
            UUID id = sender.getPlayer().getUuid();
            if (dev.tactical.paper.moderation.ModerationService.voiceMuted(id)) { // muted: nobody hears them
                e.cancel();
                long now = System.currentTimeMillis();
                Long told = mutedNotice.get(id);
                if (told == null || now - told > 5000) {
                    mutedNotice.put(id, now);
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        org.bukkit.entity.Player p = Bukkit.getPlayer(id);
                        if (p != null) dev.tactical.paper.hud.ActionBars.status(p, net.kyori.adventure.text.Component.text(
                                "You are muted in voice chat", net.kyori.adventure.text.format.NamedTextColor.RED), 40);
                    });
                }
                return;
            }
            VoiceModeration vm = voiceModeration;
            if (vm != null) vm.feed(id, e.getPacket().getOpusEncodedData());
        });
        // ignored players are muted for whoever ignores them (each receiver gets its own sound packet)
        events.registerEvent(de.maxhenkel.voicechat.api.events.StaticSoundPacketEvent.class, this::muteIgnored);
        events.registerEvent(de.maxhenkel.voicechat.api.events.EntitySoundPacketEvent.class, this::muteIgnored);
        events.registerEvent(de.maxhenkel.voicechat.api.events.LocationalSoundPacketEvent.class, this::muteIgnored);
    }

    private void muteIgnored(de.maxhenkel.voicechat.api.events.SoundPacketEvent<?> e) {
        VoicechatConnection from = e.getSenderConnection();
        VoicechatConnection to = e.getReceiverConnection();
        if (from == null || to == null) return;
        if (ignores.test(to.getPlayer().getUuid(), from.getPlayer().getUuid())) e.cancel();
    }

    // ------------------------------------------------------------------ players cannot pick their own group

    private void onJoinGroup(JoinGroupEvent e) {
        if (MOVING.get()) return;
        UUID id = e.getConnection().getPlayer().getUuid();
        boolean ours = e.getGroup() != null && isOurs(e.getGroup().getId());
        if (ours || matches.matchOf(id).isPresent()) e.cancel();
    }

    private void onLeaveGroup(LeaveGroupEvent e) {
        if (MOVING.get()) return;
        if (matches.matchOf(e.getConnection().getPlayer().getUuid()).isPresent()) e.cancel();
    }

    private boolean isOurs(UUID groupId) {
        for (EnumMap<TeamId, Group> m : teamGroups.values()) for (Group g : m.values()) if (g.getId().equals(groupId)) return true;
        for (Group g : gameGroups.values()) if (g.getId().equals(groupId)) return true;
        return false;
    }

    // ------------------------------------------------------------------ groups

    private Group create(String name) {
        byte[] pw = new byte[12];
        RANDOM.nextBytes(pw);
        return api.groupBuilder().setName(name).setPassword(java.util.HexFormat.of().formatHex(pw))
                .setType(Group.Type.ISOLATED).setPersistent(true).setHidden(true).build();
    }

    /** Puts every match player in the group they belong in (team group; one match group once the match is over). */
    private void sync() {
        VoicechatServerApi a = api;
        if (a == null) return;
        Set<UUID> inMatches = new HashSet<>();
        for (GameMatch m : matches.matches()) {
            boolean over = m.state() == MatchState.MATCH_END || m.state() == MatchState.POSTGAME;
            for (MatchMember mm : m.members()) {
                if (mm.virtual()) continue;
                inMatches.add(mm.uuid());
                VoicechatConnection c = a.getConnectionOf(mm.uuid());
                if (c == null) continue;
                Group want = over ? gameGroup(m) : teamGroup(m, mm.team());
                if (want == null) continue;
                if (c.getGroup() == null || !c.getGroup().getId().equals(want.getId())) move(c, want);
                assigned.add(mm.uuid());
            }
        }
        for (UUID id : Set.copyOf(assigned)) { // left their match: back to normal proximity voice
            if (inMatches.contains(id)) continue;
            assigned.remove(id);
            VoicechatConnection c = a.getConnectionOf(id);
            if (c != null && c.getGroup() != null && isOurs(c.getGroup().getId())) move(c, null);
        }
    }

    private Group teamGroup(GameMatch m, TeamId team) {
        return teamGroups.computeIfAbsent(m.id(), k -> new EnumMap<>(TeamId.class))
                .computeIfAbsent(team, t -> create("Team " + t.name() + " " + m.id()));
    }

    private Group gameGroup(GameMatch m) {
        return gameGroups.computeIfAbsent(m.id(), k -> create("Match " + m.id()));
    }

    private static void move(VoicechatConnection c, Group group) {
        MOVING.set(true);
        try {
            c.setGroup(group);
        } finally {
            MOVING.set(false);
        }
    }

    // ------------------------------------------------------------------ match lifecycle

    @Override
    public CompletableFuture<Void> prepare(GameMatch match, MatchService.MatchRequest request) {
        Bukkit.getScheduler().runTask(plugin, this::sync);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void teardown(GameMatch match) {
        VoicechatServerApi a = api;
        EnumMap<TeamId, Group> teams = teamGroups.remove(match.id());
        Group game = gameGroups.remove(match.id());
        if (a == null) return;
        try {
            for (MatchMember mm : match.members()) {
                assigned.remove(mm.uuid());
                VoicechatConnection c = a.getConnectionOf(mm.uuid());
                if (c != null && c.getGroup() != null) move(c, null);
            }
            if (teams != null) for (Group g : teams.values()) a.removeGroup(g.getId());
            if (game != null) a.removeGroup(game.getId());
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "[voice] could not remove the match's voice groups", ex);
        }
    }
}
