package dev.tactical.engine.pack;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The shared effect colours (one per effect, used by every item that applies it). Lives in the engine so the resource
 * pack can bake them into the particle shader, which pulls dust in these colours back to the exact colour (vanilla
 * dust darkens each particle randomly by up to 40% and shifts each channel by up to 20%).
 */
public final class EffectPalette {

    private EffectPalette() {
    }

    /** Potion effects by key (e.g. "speed"); others use their vanilla colour. */
    public static final Map<String, Integer> POTIONS = Map.ofEntries(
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

    public static final int CLEANSE = 0xE8F4FF, FLASH = 0xFFFFFF, KNOCKBACK = 0xD0A050;

    /** Every distinct colour, for the shader. */
    public static List<Integer> all() {
        List<Integer> out = new ArrayList<>();
        for (int c : POTIONS.values()) if (!out.contains(c)) out.add(c);
        for (int c : new int[]{CLEANSE, FLASH, KNOCKBACK}) if (!out.contains(c)) out.add(c);
        out.sort(null);
        return out;
    }
}
