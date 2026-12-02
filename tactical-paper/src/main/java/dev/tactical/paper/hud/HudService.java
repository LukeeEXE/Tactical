package dev.tactical.paper.hud;

import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.core.Service;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * Owns every player's action bar. Three independent parts, each with a net advance of 0 so none of them can push
 * another around (the client centres the action bar by its total width, which therefore stays 0):
 * <ul>
 *   <li>money widget on the hunger-bar row (right of centre);</li>
 *   <li>a two-line hint box (e.g. "Right-click to open the shop") centred above the hotbar;</li>
 *   <li>short status messages (plant/defuse progress, shop errors) which replace the hint's second line, or stand
 *       alone when there is no hint.</li>
 * </ul>
 * All parts are drawn without text shadow.
 */
public final class HudService implements Service {

    /** Two centred lines on a dark box. Plain strings are measured, so keep them ASCII. */
    public record Hint(String title, TextColor titleColor, String detail, TextColor detailColor) {
    }

    private record Status(Component text, String plain, long until, boolean placed) {
    }

    private static final int HINT_PADDING = 6;

    private final Plugin plugin;
    private final ConfigService config;
    private final HudText text;
    private ToIntFunction<Player> money = p -> -1;
    /** The teammate a dead player is watching (null if not spectating). */
    private Function<Player, Player> spectating = p -> null;
    private final List<Function<Player, Hint>> hints = new CopyOnWriteArrayList<>();
    private final Map<UUID, Status> status = new HashMap<>();
    private final Map<UUID, Component> lastSent = new HashMap<>();
    private final Map<UUID, Long> lastSentAt = new HashMap<>();
    private BukkitTask task;
    private long ticks;

    public HudService(Plugin plugin, ConfigService config, HudText text) {
        this.plugin = plugin;
        this.config = config;
        this.text = text;
    }

    public void setSpectatorProvider(Function<Player, Player> provider) {
        this.spectating = provider;
    }

    /** -1 = no money to show (not in a match). */
    public void setMoneyProvider(ToIntFunction<Player> provider) {
        this.money = provider;
    }

    /** Registers a hint source; the first provider returning a hint for a player wins. */
    public void addHintProvider(Function<Player, Hint> provider) {
        hints.add(provider);
    }

    public HudText text() {
        return text;
    }

    @Override
    public void enable() {
        ActionBars.install(this::setStatus);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 2L);
    }

    @Override
    public void disable() {
        if (task != null) task.cancel();
        ActionBars.install((p, t, ticks, placed) -> p.sendActionBar(t));
    }

    private void setStatus(Player p, Component c, int durationTicks, boolean placed) {
        String plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(c);
        status.put(p.getUniqueId(), new Status(c, plain, ticks + durationTicks, placed));
        render(p, true);
    }

    private void tick() {
        ticks += 2;
        for (Player p : Bukkit.getOnlinePlayers()) render(p, false);
        status.entrySet().removeIf(e -> e.getValue().until() < ticks || Bukkit.getPlayer(e.getKey()) == null);
        lastSent.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
        lastSentAt.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
    }

    private void render(Player p, boolean force) {
        int balance = config.hud().moneyEnabled() ? money.applyAsInt(p) : -1;
        Status st = status.get(p.getUniqueId());
        if (st != null && st.until() < ticks) st = null;
        Hint hint = null;
        for (Function<Player, Hint> h : hints) {
            hint = h.apply(p);
            if (hint != null) break;
        }
        Player watched = spectating.apply(p);
        if (balance < 0 && st == null && hint == null && watched == null) {
            if (lastSent.remove(p.getUniqueId()) != null) p.sendActionBar(Component.empty());
            return;
        }
        Component out = Component.empty();
        if (balance >= 0) out = out.append(moneyWidget(balance));
        if (watched != null) out = out.append(spectatorPanel(watched));
        if (st != null && st.placed()) {
            out = out.append(st.text());
        } else if (hint != null) {
            out = out.append(hintBox(hint, st));
        } else if (st != null) {
            out = out.append(HudShapes.centred(pinch(st.text(), 0).shadowColor(ShadowColor.none()), pinchWidth(st.plain())));
        }
        Component previous = lastSent.get(p.getUniqueId());
        long at = lastSentAt.getOrDefault(p.getUniqueId(), 0L);
        // Resend unchanged content every 2 s: the client fades the action bar out after ~3 s.
        if (!force && out.equals(previous) && ticks - at < 40) return;
        p.sendActionBar(out);
        lastSent.put(p.getUniqueId(), out);
        lastSentAt.put(p.getUniqueId(), ticks);
    }

    /** Text in the HUD's Pinch font, shifted {@code offsetY} px (+ down / - up). */
    private Component pinch(Component c, int offsetY) {
        return HudText.ttf(config.hud().bossbarFont(), offsetY, c);
    }

    private int pinchWidth(String plain) {
        int w = text.ttfWidth(config.hud().bossbarFont(), plain);
        return w == 0 ? HudText.vanillaWidth(plain) : w;
    }

    /**
     * Two centred Pinch lines on a dark box of fixed width, above the held item's name; a status message, if any,
     * replaces the second line. Every part has zero net advance, so nothing else on the action bar moves.
     */
    private Component hintBox(Hint hint, Status st) {
        HudConfig h = config.hud();
        Component line1 = pinch(Component.text(hint.title(), hint.titleColor()), h.actionLine1Offset());
        int w1 = pinchWidth(hint.title());
        Component line2;
        int w2;
        if (st != null) {
            line2 = pinch(st.text(), h.actionLine2Offset());
            w2 = pinchWidth(st.plain());
        } else {
            line2 = pinch(Component.text(hint.detail(), hint.detailColor()), h.actionLine2Offset());
            w2 = pinchWidth(hint.detail());
        }
        int boxWidth = Math.max(h.actionHintWidth(), Math.max(w1, w2) - 1 + 2 * HINT_PADDING); // fixed: never resizes with its text
        return Component.text()
                .append(HudShapes.centred(HudShapes.rect(HudGlyphs.ACTION_PANEL, boxWidth, "hud_actionbar", NamedTextColor.BLACK), boxWidth))
                .append(HudShapes.centred(line1, w1))
                .append(HudShapes.centred(line2, w2))
                .build()
                .shadowColor(ShadowColor.none());
    }

    /** Left edge of the spectator panel, from the centre of the screen (left of the hotbar, which is 182 px wide). */
    private static final int SPEC_LEFT = -232, SPEC_PADDING = 5;

    /**
     * Zero-advance spectator panel left of the hotbar: the watched teammate's head and name, and under it
     * "[left] [right] SWITCH PLAYER" (left-click: previous teammate, right-click: next), on a dark box.
     */
    private Component spectatorPanel(Player watched) {
        HudConfig h = config.hud();
        String name = watched.getName();
        String hintText = "SWITCH PLAYER";
        int nameX = SPEC_PADDING + h.headAdvance() + 3;
        int iconW = 6;
        int hintX = SPEC_PADDING + 2 * iconW + 3;
        int width = Math.max(nameX + pinchWidth(name), hintX + pinchWidth(hintText)) - 1 + SPEC_PADDING;
        Key bar = Key.key("tactical", "hud_actionbar");
        // every part is placed from the same pen position with a net advance of 0 (the translated "offset" keys
        // still advance by their content's width, which pushed each part further right)
        return Component.text()
                .append(at(SPEC_LEFT, HudShapes.rect(HudGlyphs.SPEC_PANEL, width, "hud_actionbar", NamedTextColor.BLACK), width))
                .append(at(SPEC_LEFT + SPEC_PADDING, Heads.text(watched.getUniqueId(), name), h.headAdvance()))
                .append(at(SPEC_LEFT + nameX, pinch(Component.text(name, NamedTextColor.WHITE), h.bossbarTextOffsetY()), pinchWidth(name)))
                .append(at(SPEC_LEFT + SPEC_PADDING,
                        Component.text(String.valueOf(HudGlyphs.SPEC_MOUSE_LEFT)).font(bar).color(NamedTextColor.WHITE), iconW))
                .append(at(SPEC_LEFT + SPEC_PADDING + iconW,
                        Component.text(String.valueOf(HudGlyphs.SPEC_MOUSE_RIGHT)).font(bar).color(NamedTextColor.WHITE), iconW))
                .append(at(SPEC_LEFT + hintX, pinch(Component.text(hintText, NamedTextColor.GRAY), 9), pinchWidth(hintText)))
                .build()
                .shadowColor(ShadowColor.none());
    }

    /** {@code c} ({@code width} px wide) drawn {@code x} px right of the pen, net advance 0. */
    private static Component at(int x, Component c, int width) {
        return Component.text().append(TextOffsets.space(x)).append(c).append(TextOffsets.space(-x - width)).build();
    }

    /** Zero-advance money widget on the hunger-bar row: panel with "$1,234" right-aligned in Pinch. */
    public Component moneyWidget(int balance) {
        HudConfig h = config.hud();
        String amount = "$" + String.format("%,d", balance);
        int amountAdvance = pinchWidth(amount);
        int panel = HudGlyphs.MONEY_PANEL_WIDTH;
        int rightPad = 3;
        Key hudFont = Key.key("tactical", "hud_money");
        Component panelGlyph = Component.text(String.valueOf(HudGlyphs.MONEY_PANEL)).font(hudFont).color(NamedTextColor.WHITE);
        Component number = pinch(Component.text(amount, NamedTextColor.WHITE), h.moneyTextOffset());
        int numberX = panel - rightPad - (amountAdvance - 1); // right-aligned on the ink, not the trailing spacing
        return Component.text()
                .append(TextOffsets.space(h.moneyLeft()))
                .append(panelGlyph).append(TextOffsets.space(-(panel + 1)))
                .append(TextOffsets.space(numberX)).append(number)
                .append(TextOffsets.space(-(h.moneyLeft() + numberX + amountAdvance)))
                .build()
                .shadowColor(ShadowColor.none());
    }
}
