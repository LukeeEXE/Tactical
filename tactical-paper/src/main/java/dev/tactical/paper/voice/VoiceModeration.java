package dev.tactical.paper.voice;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;
import dev.tactical.engine.moderation.WordFilter;
import dev.tactical.paper.moderation.ModerationService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Voice chat moderation: what players say in voice chat is turned into text on this server (Vosk, offline: no audio
 * or text leaves the server or is stored) and checked against the word filter; a hit is punished like in chat (warning
 * + 15 min voice mute, then permanent). Each speaker has their own decoder and recogniser, fed on one worker thread;
 * a pause of {@link #PAUSE_MS} ends the utterance. Words the recogniser is unsure of (below {@code min-confidence})
 * are ignored.
 */
final class VoiceModeration {

    static final long PAUSE_MS = 600;

    private record Speaker(OpusDecoder decoder, Recognizer recognizer, long[] lastPacket) {
    }

    private final Plugin plugin;
    private final ModerationService moderation;
    private final Model model;
    private final double minConfidence;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> Thread.ofPlatform().name("Tactical-VoiceMod").daemon(true).unstarted(r));
    private final Map<UUID, Speaker> speakers = new ConcurrentHashMap<>();
    private volatile VoicechatServerApi api;

    private VoiceModeration(Plugin plugin, ModerationService moderation, Model model, double minConfidence) {
        this.plugin = plugin;
        this.moderation = moderation;
        this.model = model;
        this.minConfidence = minConfidence;
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, () -> worker.execute(this::flushPauses), 10L, 10L);
    }

    /** Loads the speech model (slow: call off the main thread); empty when disabled or not installed. */
    static Optional<VoiceModeration> load(Plugin plugin, ModerationService moderation) {
        var s = moderation.settings();
        if (!s.getBoolean("voice.enabled", true)) return Optional.empty();
        Path dir = plugin.getDataFolder().toPath().resolve(s.getString("voice.model", "moderation/vosk-model"));
        if (!Files.isDirectory(dir)) {
            plugin.getLogger().warning("[moderation] voice chat is NOT moderated: no speech model at " + dir
                    + " (download one from https://alphacephei.com/vosk/models and unzip it there)");
            return Optional.empty();
        }
        try {
            LibVosk.setLogLevel(LogLevel.WARNINGS);
            Model model = new Model(dir.toString());
            plugin.getLogger().info("[moderation] voice chat moderation on (speech model " + dir.getFileName() + ")");
            return Optional.of(new VoiceModeration(plugin, moderation, model, s.getDouble("voice.min-confidence", 0.75)));
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "[moderation] voice chat is NOT moderated: the speech model could not be loaded", t);
            return Optional.empty();
        }
    }

    void setApi(VoicechatServerApi api) {
        this.api = api;
    }

    /** One 20 ms Opus frame from a speaker (voice thread): decoded and recognised on the worker. */
    void feed(UUID player, byte[] opus) {
        VoicechatServerApi a = api;
        if (a == null || opus == null || opus.length == 0) return;
        worker.execute(() -> {
            try {
                Speaker sp = speakers.computeIfAbsent(player, k -> {
                    try {
                        Recognizer r = new Recognizer(model, 16000f);
                        r.setWords(true);
                        return new Speaker(a.createDecoder(), r, new long[]{0});
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
                sp.lastPacket()[0] = System.currentTimeMillis();
                short[] pcm48 = sp.decoder().decode(opus);
                short[] pcm16 = new short[pcm48.length / 3]; // 48 kHz -> 16 kHz: average of three samples
                for (int i = 0; i < pcm16.length; i++) {
                    pcm16[i] = (short) ((pcm48[3 * i] + pcm48[3 * i + 1] + pcm48[3 * i + 2]) / 3);
                }
                if (sp.recognizer().acceptWaveForm(pcm16, pcm16.length)) check(player, sp.recognizer().getResult());
            } catch (Throwable t) {
                plugin.getLogger().log(Level.FINE, "[moderation] voice frame skipped", t);
            }
        });
    }

    /** Speakers who paused: their last words are checked and the recogniser starts over. */
    private void flushPauses() {
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Speaker> e : speakers.entrySet()) {
            Speaker sp = e.getValue();
            if (Bukkit.getPlayer(e.getKey()) == null) { // left: free its recogniser
                speakers.remove(e.getKey());
                sp.recognizer().close();
                sp.decoder().close();
                continue;
            }
            if (sp.lastPacket()[0] == 0 || now - sp.lastPacket()[0] < PAUSE_MS) continue;
            sp.lastPacket()[0] = 0;
            try {
                check(e.getKey(), sp.recognizer().getFinalResult());
                sp.decoder().resetState();
            } catch (Throwable t) {
                plugin.getLogger().log(Level.FINE, "[moderation] voice flush failed", t);
            }
        }
    }

    /** Builds the confident words of a recogniser result and runs them through the filter. */
    private void check(UUID player, String json) {
        if (json == null || json.isBlank()) return;
        StringBuilder said = new StringBuilder();
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonArray words = o.has("result") ? o.getAsJsonArray("result") : null;
            if (words == null) return;
            for (JsonElement w : words) {
                JsonObject wo = w.getAsJsonObject();
                if (wo.has("conf") && wo.get("conf").getAsDouble() < minConfidence) continue;
                said.append(wo.get("word").getAsString()).append(' ');
            }
        } catch (RuntimeException ex) {
            return;
        }
        if (said.isEmpty()) return;
        Optional<WordFilter.Match> hit = moderation.filter().find(said.toString());
        if (hit.isEmpty()) return;
        String category = hit.get().category();
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = Bukkit.getPlayer(player);
            moderation.punish(player, p != null ? p.getName() : player.toString(), ModerationService.Channel.VOICE, category);
        });
    }

    void forget(UUID player) {
        worker.execute(() -> {
            Speaker sp = speakers.remove(player);
            if (sp == null) return;
            sp.recognizer().close();
            sp.decoder().close();
        });
    }

    void shutdown() {
        worker.execute(() -> {
            for (Speaker sp : speakers.values()) {
                sp.recognizer().close();
                sp.decoder().close();
            }
            speakers.clear();
            model.close();
        });
        worker.shutdown();
        try {
            worker.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
