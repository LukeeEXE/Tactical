package dev.tactical.paper.profile;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Linking a Discord account with Discord's own login (OAuth2, scope {@code identify}): /discord link gives the player
 * a link to Discord's approval page; Discord sends their browser back to this server's small web listener
 * ({@code discord.redirect-url}), which exchanges the one-time code for the account's id and name and stores them on
 * the profile. Nothing else is read or kept (no token is stored). Off until {@code discord.enabled} and an
 * application's client id / secret are set in profile.yml.
 */
final class DiscordLink {

    private record Pending(UUID player, long expires) {
    }

    private static final String AUTHORIZE = "https://discord.com/oauth2/authorize", TOKEN = "https://discord.com/api/oauth2/token",
            ME = "https://discord.com/api/users/@me";

    private final Plugin plugin;
    private final ProfileService profiles;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private HttpServer server;
    private String clientId, clientSecret, redirect;

    DiscordLink(Plugin plugin, ProfileService profiles) {
        this.plugin = plugin;
        this.profiles = profiles;
    }

    boolean enabled() {
        return server != null;
    }

    void start() {
        stop();
        var c = profiles.settings();
        if (!c.getBoolean("discord.enabled", false)) return;
        clientId = c.getString("discord.client-id", "");
        clientSecret = c.getString("discord.client-secret", "");
        redirect = c.getString("discord.redirect-url", "");
        if (clientId.isBlank() || clientSecret.isBlank() || redirect.isBlank()) {
            plugin.getLogger().warning("[discord] linking is enabled but client-id, client-secret or redirect-url is missing: off");
            return;
        }
        try {
            String path = URI.create(redirect).getPath();
            server = HttpServer.create(new InetSocketAddress(c.getInt("discord.port", 8765)), 0);
            server.createContext(path == null || path.isEmpty() ? "/" : path, this::callback);
            server.setExecutor(java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "tactical-discord-link");
                t.setDaemon(true);
                return t;
            }));
            server.start();
            plugin.getLogger().info("[discord] account linking listening on port " + c.getInt("discord.port", 8765));
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "[discord] could not start the link listener", e);
            server = null;
        }
    }

    void stop() {
        if (server != null) server.stop(0);
        server = null;
    }

    /** /discord link: a one-time approval link (valid 10 minutes). */
    void begin(Player p) {
        if (!enabled()) {
            p.sendMessage(Component.text("Discord linking is not set up on this server yet.", NamedTextColor.GRAY));
            return;
        }
        byte[] b = new byte[18];
        random.nextBytes(b);
        String state = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        long now = System.currentTimeMillis();
        pending.values().removeIf(x -> x.expires() < now || x.player().equals(p.getUniqueId()));
        pending.put(state, new Pending(p.getUniqueId(), now + 10 * 60_000L));
        String url = AUTHORIZE + "?client_id=" + enc(clientId) + "&response_type=code&scope=identify&prompt=consent"
                + "&redirect_uri=" + enc(redirect) + "&state=" + enc(state);
        p.sendMessage(Component.text()
                .append(Component.text("Link your Discord account: ", NamedTextColor.GRAY))
                .append(Component.text("[open Discord]", NamedTextColor.BLUE).decorate(TextDecoration.UNDERLINED)
                        .clickEvent(ClickEvent.openUrl(url)).hoverEvent(HoverEvent.showText(Component.text("Opens Discord's approval page"))))
                .append(Component.text(" (valid for 10 minutes; only your Discord name and id are read)", NamedTextColor.DARK_GRAY))
                .build());
    }

    private void callback(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex.getRequestURI().getRawQuery());
        Pending pe = q.get("state") == null ? null : pending.remove(q.get("state"));
        if (pe == null || pe.expires() < System.currentTimeMillis() || q.get("code") == null) {
            respond(ex, 400, "This link has expired or was already used. Type /discord link in game for a new one.");
            return;
        }
        try {
            String form = "client_id=" + enc(clientId) + "&client_secret=" + enc(clientSecret) + "&grant_type=authorization_code"
                    + "&code=" + enc(q.get("code")) + "&redirect_uri=" + enc(redirect);
            HttpResponse<String> tok = http.send(HttpRequest.newBuilder(URI.create(TOKEN)).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (tok.statusCode() != 200) throw new IOException("token " + tok.statusCode());
            String access = JsonParser.parseString(tok.body()).getAsJsonObject().get("access_token").getAsString();
            HttpResponse<String> me = http.send(HttpRequest.newBuilder(URI.create(ME)).timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + access).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (me.statusCode() != 200) throw new IOException("user " + me.statusCode());
            JsonObject u = JsonParser.parseString(me.body()).getAsJsonObject();
            String id = u.get("id").getAsString();
            String name = u.has("username") && !u.get("username").isJsonNull() ? u.get("username").getAsString() : id;
            profiles.setDiscord(pe.player(), id, name);
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player p = Bukkit.getPlayer(pe.player());
                if (p != null) p.sendMessage(Component.text("Discord account linked: " + name, NamedTextColor.GREEN));
            });
            respond(ex, 200, "Your Discord account " + esc(name) + " is now linked. You can close this page.");
        } catch (IOException | InterruptedException | RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "[discord] linking failed", e);
            respond(ex, 502, "Discord did not confirm the link. Please try again with /discord link.");
        }
    }

    private static void respond(HttpExchange ex, int status, String text) throws IOException {
        byte[] body = ("<!doctype html><meta charset=utf-8><title>Tactical</title><body style=\"font-family:sans-serif;"
                + "background:#1e1f24;color:#e4e8fa;display:flex;align-items:center;justify-content:center;height:90vh\"><p>"
                + text + "</p></body>").getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(status, body.length);
        try (var out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String part : raw.split("&")) {
            int i = part.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(part.substring(0, i), StandardCharsets.UTF_8), URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
