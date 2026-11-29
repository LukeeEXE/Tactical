package dev.tactical.paper.item;

import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.paper.hud.ChatStyle;
import dev.tactical.paper.hud.HudText;
import dev.tactical.paper.hud.TextOffsets;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Material;

/**
 * Small item icons for lore lines (8 px, on the text line): the kit utility lists. Potions are the bottle with its
 * liquid overlay drawn on top, tinted with the item's colour. An amount above 1 is drawn like in the hotbar: white
 * digits over the icon's bottom-right corner, a little lower.
 */
public final class LoreIcons {

    private LoreIcons() {
    }

    /** {@code base} and optional {@code overlay} glyph for a custom item, or 0 when there is no icon. */
    private static char[] glyphs(ItemDefinition d) {
        if (d.isWeapon()) return new char[]{0, 0};
        return switch (d.type()) {
            case "shot" -> new char[]{HudGlyphs.LORE_SHOT, HudGlyphs.LORE_SHOT_OVERLAY};
            case "potion" -> new char[]{HudGlyphs.LORE_POTION, HudGlyphs.LORE_POTION_OVERLAY};
            case "throwable_potion" -> d.name().contains("Splash") || d.id().contains("splash")
                    ? new char[]{HudGlyphs.LORE_SPLASH, HudGlyphs.LORE_SPLASH_OVERLAY}
                    : new char[]{HudGlyphs.LORE_THROWABLE, HudGlyphs.LORE_THROWABLE_OVERLAY};
            case "timed_potion" -> new char[]{HudGlyphs.LORE_TIMED, HudGlyphs.LORE_TIMED_OVERLAY};
            case "timed_lingering_potion" -> new char[]{HudGlyphs.LORE_LINGERING, HudGlyphs.LORE_LINGERING_OVERLAY};
            case "timed_smoke_potion" -> new char[]{HudGlyphs.LORE_SMOKE, HudGlyphs.LORE_SMOKE_OVERLAY};
            default -> new char[]{0, 0};
        };
    }

    private static char glyph(Material m) {
        return switch (m) {
            case COBWEB -> HudGlyphs.LORE_COBWEB;
            case TNT -> HudGlyphs.LORE_TNT;
            case SPECTRAL_ARROW -> HudGlyphs.LORE_SPECTRAL_ARROW;
            case GOLDEN_APPLE, ENCHANTED_GOLDEN_APPLE -> HudGlyphs.LORE_GOLDEN_APPLE;
            case INFESTED_STONE -> HudGlyphs.LORE_CONSTRUCTION;
            default -> 0;
        };
    }

    /** Icon of a custom item (with its amount), or null if it has none. */
    public static Component icon(ItemDefinition d, int amount) {
        char[] g = glyphs(d);
        if (g[0] == 0) return null;
        return build(g[0], g[1], d.color(), amount);
    }

    /** Icon of a vanilla item (with its amount), or null if it has none. */
    public static Component icon(Material m, int amount) {
        char g = glyph(m);
        return g == 0 ? null : build(g, (char) 0, null, amount);
    }

    private static Component build(char base, char overlay, TextColor tint, int amount) {
        TextComponent.Builder b = Component.text();
        b.append(ChatStyle.icon(base).color(NamedTextColor.WHITE));
        int adv = ChatStyle.advance(base);
        if (overlay != 0) {
            // no text shadow: it would darken the bottle under the liquid
            b.append(TextOffsets.space(-adv)).append(ChatStyle.icon(overlay).color(tint == null ? NamedTextColor.WHITE : tint)
                    .shadowColor(net.kyori.adventure.text.format.ShadowColor.none()));
        }
        if (amount > 1) { // hotbar style: digits over the bottom-right corner, shifted down
            String n = String.valueOf(amount);
            int w = HudText.vanillaWidth(n);
            b.append(TextOffsets.space(-w + 1))
                    .append(TextOffsets.vertical(3, Component.text(n, NamedTextColor.WHITE)))
                    .append(TextOffsets.space(-1));
        }
        return b.build();
    }

    // ------------------------------------------------------------------ weapon damage

    /** Melee damage of vanilla weapons (Java Edition), 0 if not a melee weapon. */
    public static double meleeDamage(Material m) {
        return switch (m) {
            case WOODEN_SWORD, GOLDEN_SWORD -> 4;
            case STONE_SWORD -> 5;
            case IRON_SWORD -> 6;
            case DIAMOND_SWORD -> 7;
            case NETHERITE_SWORD -> 8;
            case WOODEN_AXE, GOLDEN_AXE -> 7;
            case STONE_AXE, IRON_AXE, DIAMOND_AXE -> 9;
            case NETHERITE_AXE -> 10;
            case TRIDENT -> 9;
            case MACE -> 6;
            default -> 0;
        };
    }

    /** Arrow damage at full draw (bow) or a loaded shot (crossbow), 0 if not a ranged weapon. */
    public static double arrowDamage(Material m) {
        return switch (m) {
            case BOW -> 6;
            case CROSSBOW -> 9;
            default -> 0;
        };
    }

    /**
     * Usage-style damage lines of a weapon: melee "Left-Click to Deal 2.5 [heart]"; bow "Right-Click to Shoot 3 [heart]";
     * crossbow "Hold Right-Click to Load" then "Right-Click to Shoot 4.5 [heart]"; plus "Cannot be held in the offhand"
     * for main-hand-only weapons.
     */
    public static java.util.List<Component> weaponLines(Material m, double melee, double arrow, boolean offhand) {
        java.util.List<Component> out = new java.util.ArrayList<>();
        if (melee > 0) out.add(damageLine(false, melee));
        if (arrow > 0 && m == Material.CROSSBOW) out.add(usage(HudGlyphs.MOUSE_RIGHT, "Hold Right-Click to Load"));
        if (arrow > 0) out.add(damageLine(true, arrow));
        if (!offhand) {
            out.add(Component.text()
                    .append(Component.text("\u2716", NamedTextColor.RED))
                    .append(Component.text(" > ", NamedTextColor.GRAY))
                    .append(Component.text("Cannot be held in the offhand", NamedTextColor.RED)).build());
        }
        return out;
    }

    private static Component usage(char mouse, String text) {
        return Component.text()
                .append(Component.text(String.valueOf(mouse)).font(net.kyori.adventure.key.Key.key("tactical", "hud_chat"))
                        .color(NamedTextColor.WHITE))
                .append(Component.text(" > ", NamedTextColor.GRAY))
                .append(Component.text(text, ItemLore.USAGE)).build();
    }

    /** "[mouse] > Left-Click to Deal 2.5 [heart]" or "[mouse] > Right-Click to Shoot 3 [heart]" (hearts = damage / 2). */
    public static Component damageLine(boolean ranged, double damage) {
        double hearts = damage / 2;
        String h = hearts == Math.floor(hearts) ? String.valueOf((int) hearts) : String.format(java.util.Locale.ROOT, "%.1f", hearts)
                .replaceAll("0+$", "").replaceAll("\\.$", "");
        return Component.text()
                .append(Component.text(String.valueOf(ranged ? HudGlyphs.MOUSE_RIGHT : HudGlyphs.MOUSE_LEFT))
                        .font(net.kyori.adventure.key.Key.key("tactical", "hud_chat")).color(NamedTextColor.WHITE))
                .append(Component.text(" > ", NamedTextColor.GRAY))
                .append(Component.text(ranged ? "Right-Click to Shoot " : "Left-Click to Deal ", ItemLore.USAGE))
                .append(Component.text(h + " ", NamedTextColor.WHITE))
                .append(ChatStyle.icon(HudGlyphs.LORE_HEART).color(NamedTextColor.WHITE))
                .build();
    }
}
