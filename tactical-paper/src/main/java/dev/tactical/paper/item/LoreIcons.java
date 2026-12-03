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
            case "potion" -> d.material() == Material.SPLASH_POTION || d.material() == Material.LINGERING_POTION
                    ? new char[]{HudGlyphs.LORE_SPLASH, HudGlyphs.LORE_SPLASH_OVERLAY}
                    : new char[]{HudGlyphs.LORE_POTION, HudGlyphs.LORE_POTION_OVERLAY};
            case "pulsing_potion" -> new char[]{HudGlyphs.LORE_PULSING, HudGlyphs.LORE_PULSING_OVERLAY};
            case "stationary_potion" -> new char[]{HudGlyphs.LORE_STATIONARY, HudGlyphs.LORE_STATIONARY_OVERLAY};
            case "detonatable_potion" -> new char[]{HudGlyphs.LORE_DETONATABLE, HudGlyphs.LORE_DETONATABLE_OVERLAY};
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

    /** Every lore icon is padded to this width so the names after them line up (the widest icon's advance). */
    private static int iconWidth() {
        int w = 0;
        for (char c = HudGlyphs.LORE_COBWEB; c < HudGlyphs.LORE_HEART; c++) w = Math.max(w, ChatStyle.advance(c));
        w = Math.max(w, Math.max(ChatStyle.advance(HudGlyphs.LORE_PULSING), ChatStyle.advance(HudGlyphs.LORE_STATIONARY)));
        return w;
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
        int pad = iconWidth() - adv;
        if (pad > 0) b.append(TextOffsets.space(pad)); // align the names after narrower icons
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

    /** Dark red for damage amounts (and their hearts) in negative descriptions. */
    public static final net.kyori.adventure.text.format.TextColor DAMAGE = net.kyori.adventure.text.format.TextColor.color(0x962424);

    /** "2.5" (hearts, from half-hearts / damage points). */
    public static String hearts(double damage) {
        double hearts = damage / 2;
        return hearts == Math.floor(hearts) ? String.valueOf((int) hearts)
                : String.format(java.util.Locale.ROOT, "%.2f", hearts).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    /** "2.5" and a heart, both dark red. */
    public static Component damage(String amount) {
        return Component.text()
                .append(Component.text(amount, DAMAGE))
                .append(ChatStyle.icon(HudGlyphs.LORE_HEART).color(DAMAGE))
                .build();
    }

    /** A weapon's description lines (light red, damage in dark red) and its usage lines. */
    public record WeaponLore(java.util.List<Component> description, java.util.List<Component> usage) {
    }

    /**
     * Melee: "Deals 2.5[heart] of damage per hit." / Left-Click to Attack. Bow: "Fires arrows that deal from 0.5 - 4[heart]
     * of damage based on charge time." / Hold Right-Click to Draw, Release to Shoot. Crossbow: "Fires arrows that deal
     * 4.5[heart] of damage." / Hold Right-Click to Load, Right-Click to Shoot. Plus the attack speed when set, and
     * "Cannot be held in the offhand" for main-hand-only weapons.
     */
    public static WeaponLore weapon(Material m, double melee, double arrowBonus, double attackSpeed, boolean offhand,
                                    boolean critical, int fullChargeTicks, double fullChargeDamage) {
        java.util.List<Component> desc = new java.util.ArrayList<>(), use = new java.util.ArrayList<>();
        net.kyori.adventure.text.format.TextColor red = NamedTextColor.RED;
        if (m == Material.BOW && fullChargeTicks > 0) {
            String secs = fullChargeTicks % 20 == 0 ? String.valueOf(fullChargeTicks / 20) : String.valueOf(fullChargeTicks / 20.0);
            desc.add(Component.text().append(Component.text("Fires arrows that deal from ", red))
                    .append(Component.text(hearts(1 + arrowBonus) + " - ", DAMAGE)).append(damage(hearts(8 + arrowBonus))).build());
            desc.add(Component.text().append(Component.text("based on charge time; fully drawn (", red))
                    .append(Component.text(secs + "s", NamedTextColor.WHITE)).append(Component.text(") a", red)).build());
            desc.add(Component.text().append(Component.text("faster arrow that deals ", red)).append(damage(hearts(fullChargeDamage)))
                    .append(Component.text(".", red)).build());
            use.add(usage(HudGlyphs.MOUSE_RIGHT, "Hold Right-Click to Draw, Release to Shoot"));
        } else if (m == Material.BOW) {
            desc.add(Component.text().append(Component.text("Fires arrows that deal from ", red))
                    .append(Component.text(hearts(1 + arrowBonus) + " - ", DAMAGE)).append(damage(hearts(8 + arrowBonus))).build());
            desc.add(Component.text("of damage based on charge time.", red));
            use.add(usage(HudGlyphs.MOUSE_RIGHT, "Hold Right-Click to Draw, Release to Shoot"));
        } else if (m == Material.CROSSBOW) {
            desc.add(Component.text().append(Component.text("Fires arrows that deal ", red))
                    .append(damage(hearts(9 + arrowBonus))).append(Component.text(" of damage.", red)).build());
            use.add(usage(HudGlyphs.MOUSE_RIGHT, "Hold Right-Click to Load"));
            use.add(usage(HudGlyphs.MOUSE_RIGHT, "Right-Click to Shoot"));
        } else if (melee > 0 && !critical) {
            desc.add(Component.text().append(Component.text("Deals ", red)).append(damage(hearts(melee)))
                    .append(Component.text(" per hit; no critical hits.", red)).build());
            use.add(usage(HudGlyphs.MOUSE_LEFT, "Left-Click to Attack"));
        } else if (melee > 0) {
            // a critical hit (falling) deals 1.5x
            desc.add(Component.text().append(Component.text("Deals ", red)).append(damage(hearts(melee)))
                    .append(Component.text(" per hit, ", red)).append(damage(hearts(melee * 1.5)))
                    .append(Component.text(" on a", red)).build());
            desc.add(Component.text("critical hit.", red));
            use.add(usage(HudGlyphs.MOUSE_LEFT, "Left-Click to Attack"));
        }
        if (attackSpeed > 0) {
            String sp = attackSpeed == Math.floor(attackSpeed) ? String.valueOf((int) attackSpeed) : String.valueOf(attackSpeed);
            desc.add(Component.text().append(Component.text("Attack speed: ", red))
                    .append(Component.text(sp + " hits/s", NamedTextColor.WHITE)).build());
        }
        if (!offhand) {
            use.add(Component.text()
                    .append(Component.text("\u2716", NamedTextColor.RED))
                    .append(Component.text(" > ", NamedTextColor.GRAY))
                    .append(Component.text("Cannot be held in the offhand", NamedTextColor.RED)).build());
        }
        return new WeaponLore(desc, use);
    }

    private static Component usage(char mouse, String text) {
        return Component.text()
                .append(Component.text(String.valueOf(mouse)).font(net.kyori.adventure.key.Key.key("tactical", "hud_chat"))
                        .color(NamedTextColor.WHITE))
                .append(Component.text(" > ", NamedTextColor.GRAY))
                .append(Component.text(text, ItemLore.USAGE)).build();
    }

}
