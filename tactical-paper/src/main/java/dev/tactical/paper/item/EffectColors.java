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

    private static final Map<String, Integer> POTIONS = dev.tactical.engine.pack.EffectPalette.POTIONS;
    private static final int CLEANSE = dev.tactical.engine.pack.EffectPalette.CLEANSE,
            FLASH = dev.tactical.engine.pack.EffectPalette.FLASH, KNOCKBACK = dev.tactical.engine.pack.EffectPalette.KNOCKBACK;

    public static TextColor of(ItemEffect e) {
        return switch (e) {
            case PotionItemEffect p -> TextColor.color(rgb(p.effect()));
            case CleanseItemEffect c -> TextColor.color(CLEANSE);
            case FlashItemEffect f -> TextColor.color(FLASH);
            case KnockbackItemEffect k -> TextColor.color(KNOCKBACK);
            case MirageItemEffect m -> TextColor.color(dev.tactical.engine.pack.EffectPalette.CUSTOM.get("mirage"));
            case HealItemEffect h -> TextColor.color(rgb(PotionEffectType.INSTANT_HEALTH));
            case RegenerationItemEffect r -> TextColor.color(rgb(PotionEffectType.REGENERATION));
            case ReviveItemEffect r -> TextColor.color(dev.tactical.engine.pack.EffectPalette.CUSTOM.get("revive"));
            case TimedEffect t -> TextColor.color(dev.tactical.engine.pack.EffectPalette.CUSTOM.getOrDefault(t.type(), 0x3FD6E0));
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
