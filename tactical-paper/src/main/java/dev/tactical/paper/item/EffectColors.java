package dev.tactical.paper.item;

import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Color;
import org.bukkit.potion.PotionEffectType;

import java.util.Map;

/**
 * One colour per effect, shared by every item that applies it (shots, timed / throwable / lingering potions, smokes)
 * and by the health-bar tint: Speed is the same cyan everywhere, Slowness the same purple, and so on. An item takes the
 * colour of its first effect; effects not listed here use their vanilla potion colour. An item may still set its own
 * {@code color:} to override it.
 */
public final class EffectColors {

    private EffectColors() {
    }

    /** Potion effects by key (e.g. "speed"). */
    private static final Map<String, Integer> POTIONS = Map.ofEntries(
            Map.entry("speed", 0x3FD6E0),
            Map.entry("slowness", 0x6B5A8E),
            Map.entry("regeneration", 0xF2557A),
            Map.entry("instant_health", 0xF2557A),
            Map.entry("poison", 0x4E9331),
            Map.entry("weakness", 0x5A6470),
            Map.entry("blindness", 0x2A2A34),
            Map.entry("glowing", 0xE8E06A),
            Map.entry("jump_boost", 0x9CE05A),
            Map.entry("mining_fatigue", 0x8A7A3A),
            Map.entry("strength", 0xD8553A),
            Map.entry("resistance", 0x8A8FA8),
            Map.entry("absorption", 0xFFC94A));

    private static final int CLEANSE = 0xE8F4FF, FLASH = 0xFFFFFF, KNOCKBACK = 0xD0A050;

    public static TextColor of(ItemEffect e) {
        return switch (e) {
            case PotionItemEffect p -> TextColor.color(rgb(p.effect()));
            case CleanseItemEffect c -> TextColor.color(CLEANSE);
            case FlashItemEffect f -> TextColor.color(FLASH);
            case KnockbackItemEffect k -> TextColor.color(KNOCKBACK);
            default -> TextColor.color(0x3FD6E0);
        };
    }

    public static Color of(PotionEffectType type) {
        return Color.fromRGB(rgb(type));
    }

    private static int rgb(PotionEffectType type) {
        Integer c = POTIONS.get(type.getKey().getKey());
        return c != null ? c : type.getColor().asRGB();
    }
}
