package dev.tactical.paper.hud;

import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.engine.id.MatchId;
import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.object.ObjectContents;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * On-screen kill feed, top right: one row per elimination (newest at the bottom, gone after a few seconds), drawn on
 * the boss bar lines so the first row lines up with the first boss bar. A row is the killer's head and name and the
 * weapon icon on a pointed box in the killer's team colour, then the victim's head and name on a box in theirs.
 * <p>
 * Players pick where eliminations show with {@code /killfeed chat|screen|both} (stored on the player; default chat).
 */
public final class KillFeed {

    public enum Mode { CHAT, SCREEN, BOTH }

    private static final NamespacedKey MODE_KEY = new NamespacedKey("tactical", "killfeed");
    private static final NamespacedKey ITEM_ID = new NamespacedKey("tactical", "item_id");
    private static final String FONT = "hud_bossbar";
    private static final int PAD = 3, HEAD = 8, GAP = 3, BOX_H = 10;

    /** One drawn row and its width in px. */
    public record Row(Component component, int width) {
    }

    private record Entry(Row row, long expiresAt) {
    }

    private final dev.tactical.paper.config.ConfigService config;
    private final HudText text;
    private final Map<MatchId, Deque<Entry>> feeds = new ConcurrentHashMap<>();

    public KillFeed(dev.tactical.paper.config.ConfigService config, HudText text) {
        this.config = config;
        this.text = text;
    }

    // ------------------------------------------------------------------ preference

    public static Mode mode(Player p) {
        String s = p.getPersistentDataContainer().get(MODE_KEY, PersistentDataType.STRING);
        if (s == null) return Mode.CHAT;
        try {
            return Mode.valueOf(s.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Mode.CHAT;
        }
    }

    public static boolean wantsChat(Player p) {
        return mode(p) != Mode.SCREEN;
    }

    public static boolean wantsScreen(Player p) {
        return mode(p) != Mode.CHAT;
    }

    /** {@code /killfeed chat|screen|both}; without an argument it shows the current choice. */
    public static LiteralCommandNode<CommandSourceStack> command() {
        var root = Commands.literal("killfeed")
                .requires(src -> src.getExecutor() instanceof Player)
                .executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_INFO, NamedTextColor.GRAY, Component.text(
                            "Eliminations show in: " + describe(mode(p)) + ". Use /killfeed chat|screen|both", NamedTextColor.GRAY)));
                    return 1;
                });
        for (Mode m : Mode.values()) {
            root.then(Commands.literal(m.name().toLowerCase(Locale.ROOT)).executes(ctx -> {
                Player p = (Player) ctx.getSource().getExecutor();
                p.getPersistentDataContainer().set(MODE_KEY, PersistentDataType.STRING, m.name().toLowerCase(Locale.ROOT));
                p.sendMessage(ChatStyle.line(HudGlyphs.CHAT_CHECK, NamedTextColor.GREEN,
                        Component.text("Eliminations now show in " + describe(m) + ".", NamedTextColor.GREEN)));
                return 1;
            }));
        }
        return root.build();
    }

    private static String describe(Mode m) {
        return switch (m) {
            case CHAT -> "chat";
            case SCREEN -> "the kill feed (top right)";
            case BOTH -> "chat and the kill feed";
        };
    }

    // ------------------------------------------------------------------ entries

    /** Adds a kill (killer may be null: the victim died on their own) and drops the oldest rows over the limit. */
    public void add(GameMatch match, UUID killer, UUID victim, String method) {
        HudConfig h = config.hud();
        Row row = row(match, killer, victim, method);
        if (row == null) return;
        Deque<Entry> d = feeds.computeIfAbsent(match.id(), k -> new ArrayDeque<>());
        synchronized (d) {
            d.addLast(new Entry(row, System.currentTimeMillis() + h.killfeedSeconds() * 1000L));
            while (d.size() > h.killfeedRows()) d.removeFirst();
        }
    }

    /** The live rows, oldest first (expired ones are removed). */
    public List<Row> rows(GameMatch match) {
        Deque<Entry> d = feeds.get(match.id());
        if (d == null) return List.of();
        long now = System.currentTimeMillis();
        List<Row> out = new ArrayList<>();
        synchronized (d) {
            d.removeIf(e -> e.expiresAt() <= now);
            for (Entry e : d) out.add(e.row());
        }
        return out;
    }

    public void clear(GameMatch match) {
        feeds.remove(match.id());
    }

    /**
     * The whole feed for one boss bar line (zero advance, so the client centres it on the screen centre): every row
     * ends {@code right} px right of the centre and is colour-coded with its row number, which the pack's text shader
     * reads to lift the rows onto the first boss bar line, 12 px apart.
     */
    public Component line(List<Row> rows) {
        int right = config.hud().killfeedRight();
        TextComponent.Builder b = Component.text();
        for (int k = 0; k < rows.size() && k < 8; k++) {
            Row row = rows.get(k);
            int x = right - row.width();
            b.append(TextOffsets.space(x)).append(mark(row.component(), k, true)).append(TextOffsets.space(-x - row.width()));
        }
        return b.build().shadowColor(ShadowColor.none());
    }

    /** Re-colours a row so red & 15 == 3, green & 15 == 13 and blue & 7 == row (a barely visible change). */
    private static Component mark(Component c, int row, boolean root) {
        net.kyori.adventure.text.format.TextColor col = c.color();
        if (col == null && root) col = NamedTextColor.WHITE;
        if (col != null) {
            int r = (col.red() & ~15) | 3, g = (col.green() & ~15) | 13, bl = (col.blue() & ~7) | row;
            c = c.color(net.kyori.adventure.text.format.TextColor.color(r, g, bl));
        }
        List<Component> kids = new ArrayList<>(c.children().size());
        for (Component ch : c.children()) kids.add(mark(ch, row, false));
        return c.children(kids);
    }

    // ------------------------------------------------------------------ drawing

    private Row row(GameMatch match, UUID killer, UUID victim, String method) {
        MatchMember v = match.member(victim).orElse(null);
        if (v == null) return null;
        MatchMember k = killer == null || killer.equals(victim) ? null : match.member(killer).orElse(null);
        TextComponent.Builder b = Component.text();
        int x = 0;
        int victimStart = 0;
        if (k != null) {
            Name kn = name(k.name());
            Icon icon = methodIcon(method);
            int inner = PAD + HEAD + GAP + kn.width() + (icon == null ? 0 : GAP + icon.width()) + 2;
            int width = inner + HudGlyphs.STRIP_POINT; // pointed right end
            b.append(HudShapes.rect(HudGlyphs.STRIP_POINT_RIGHT, width, FONT, TeamStyle.color(k.team())))
                    .append(TextOffsets.space(-width + PAD))
                    .append(head(k)).append(TextOffsets.space(GAP))
                    .append(kn.component());
            if (icon != null) b.append(TextOffsets.space(GAP)).append(icon.component());
            x = PAD + HEAD + GAP + kn.width() + (icon == null ? 0 : GAP + icon.width());
            victimStart = width - HudGlyphs.STRIP_POINT; // slanted edges meet with a 1 px gap
        }
        Name vn = name(v.name());
        boolean ownDeath = k == null;
        int lead = BOX_H + 1; // clear of the slanted left edge
        int vInner = lead + (ownDeath ? 9 + GAP : 0) + HEAD + GAP + vn.width() + PAD + 1;
        b.append(TextOffsets.space(victimStart - x))
                .append(HudShapes.rect(HudGlyphs.FEED_VICTIM, vInner, FONT, TeamStyle.color(v.team())))
                .append(TextOffsets.space(-vInner + lead));
        if (ownDeath) {
            char g = ownDeathGlyph(method);
            b.append(ChatStyle.icon(g)).append(TextOffsets.space(9 - ChatStyle.advance(g) + GAP));
        }
        b.append(head(v)).append(TextOffsets.space(GAP)).append(vn.component()).append(TextOffsets.space(PAD + 1));
        int width = victimStart + vInner;
        return new Row(b.build().shadowColor(ShadowColor.none()), width);
    }

    private Component head(MatchMember m) {
        if (m.virtual()) return Component.text().append(TextOffsets.space(2)).append(Component.text("o", NamedTextColor.WHITE))
                .append(TextOffsets.space(HEAD - 2 - 6)).build();
        return Component.text().append(Heads.text(m.uuid(), m.name())).append(TextOffsets.space(HEAD - config.hud().headAdvance())).build();
    }

    private record Name(Component component, int width) {
    }

    /** White name: in the boss bar's TTF font (capitals) when it has every character, else the game font. */
    private Name name(String raw) {
        HudConfig h = config.hud();
        String upper = raw.toUpperCase(Locale.ROOT);
        if (text.ttfHasAll(h.bossbarFont(), upper)) {
            int w = text.ttfWidth(h.bossbarFont(), upper);
            if (w > 0) {
                return new Name(HudText.ttf(h.bossbarFont(), h.scoreOffsetY(), Component.text(upper, NamedTextColor.WHITE)), w);
            }
        }
        return new Name(Component.text(raw, NamedTextColor.WHITE), HudText.vanillaWidth(raw));
    }

    private record Icon(Component component, int width) {
    }

    /**
     * The weapon's icon: the tooltip icon of utility items (tinted potions, TNT, cobwebs...), else the item's own
     * texture as an inline sprite (custom weapons: their tactical:item texture).
     */
    /** Kill method -> its feed icon: melee, ranged (bows, crossbows, tridents, projectiles), fall / void, else utility. */
    static char methodGlyph(String method) {
        return switch (method == null ? "generic" : method) {
            case "melee", "thorns" -> HudGlyphs.FEED_MELEE;
            case "bow", "trident", "projectile" -> HudGlyphs.FEED_RANGED;
            case "fall", "void" -> HudGlyphs.FEED_FALL;
            default -> HudGlyphs.FEED_UTILITY;
        };
    }

    private static Icon methodIcon(String method) {
        char g = methodGlyph(method);
        return new Icon(ChatStyle.icon(g), ChatStyle.advance(g));
    }

    /** A death without a killer: the fall icon for falls / the void, the skull otherwise. */
    private static char ownDeathGlyph(String method) {
        return "fall".equals(method) || "void".equals(method) ? HudGlyphs.FEED_FALL : HudGlyphs.CHAT_KILL;
    }

    private Icon icon(ItemStack item) {
        if (item == null || item.getType().isAir()) return null;
        String id = item.hasItemMeta() ? item.getItemMeta().getPersistentDataContainer().get(ITEM_ID, PersistentDataType.STRING) : null;
        if (id != null) {
            dev.tactical.paper.item.ItemDefinition d = config.items().get(id);
            if (d != null && !d.isWeapon()) {
                Component c = dev.tactical.paper.item.LoreIcons.icon(d, 1);
                if (c != null) return new Icon(c, loreIconWidth());
            }
        }
        Component lore = dev.tactical.paper.item.LoreIcons.icon(item.getType(), 1);
        if (lore != null) return new Icon(lore, loreIconWidth());
        Key sprite = sprite(item);
        if (sprite == null) return null;
        return new Icon(Component.object(ObjectContents.sprite(Key.key("minecraft", "items"), sprite)), 8);
    }

    private static int loreIconWidth() {
        int w = 0;
        for (char c = HudGlyphs.LORE_COBWEB; c < HudGlyphs.LORE_HEART; c++) w = Math.max(w, ChatStyle.advance(c));
        return w;
    }

    /** Texture of an item in the items atlas. */
    private static Key sprite(ItemStack item) {
        Key model = item.getData(DataComponentTypes.ITEM_MODEL);
        if (model != null && model.namespace().equals("tactical")) {
            String path = model.value();
            if (path.equals("compound_crossbow")) path = "compound_crossbow_standby";
            return Key.key("tactical", "item/" + path);
        }
        Material m = item.getType();
        String name = m.getKey().getKey();
        return switch (m) {
            case CROSSBOW -> Key.key("minecraft", "item/crossbow_standby");
            case TNT, COBWEB, INFESTED_STONE -> null; // block textures (their lore icons are used instead)
            default -> m.isBlock() ? null : Key.key("minecraft", "item/" + name);
        };
    }
}
