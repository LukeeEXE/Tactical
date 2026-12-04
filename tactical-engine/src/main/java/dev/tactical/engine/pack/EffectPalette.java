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

    /** Potion effects by key (e.g. "speed"): the vanilla effect colours (from the 26.3 server). */
    public static final Map<String, Integer> POTIONS = Map.ofEntries(
            Map.entry("speed", 0x33EBFF),
            Map.entry("slowness", 0x8BAFE0),
            Map.entry("haste", 0xD9C043),
            Map.entry("mining_fatigue", 0x4A4217),
            Map.entry("strength", 0xFFC700),
            Map.entry("instant_health", 0xF82423),
            Map.entry("instant_damage", 0xA9656A),
            Map.entry("jump_boost", 0xFDFF84),
            Map.entry("nausea", 0x551D4A),
            Map.entry("regeneration", 0xCD5CAB),
            Map.entry("resistance", 0x9146F0),
            Map.entry("fire_resistance", 0xFF9900),
            Map.entry("invisibility", 0xF6F6F6),
            Map.entry("blindness", 0x1F1F23),
            Map.entry("night_vision", 0xC2FF66),
            Map.entry("weakness", 0x484D48),
            Map.entry("poison", 0x87A363),
            Map.entry("wither", 0x736156),
            Map.entry("absorption", 0x2552A5),
            Map.entry("glowing", 0x94A061),
            Map.entry("levitation", 0xCEFFFF),
            Map.entry("slow_falling", 0xF3CFB9),
            Map.entry("darkness", 0x292721));

    public static final int CLEANSE = 0xE8F4FF, FLASH = 0xFFFFFF, KNOCKBACK = 0xD0A050;

    /** The custom effects (TimedEffect kinds, by id). */
    public static final Map<String, Integer> CUSTOM = Map.ofEntries(
            Map.entry("recalling", 0x8A5CF6),
            Map.entry("suppression", 0x7A8290),
            Map.entry("constraining", 0xD9622B),
            Map.entry("vulnerability", 0xE0234E),
            Map.entry("weakness", 0x484D48),
            Map.entry("revealing", 0x94A061),
            Map.entry("weaving", 0xDADADA),
            Map.entry("levitation", 0xCEFFFF),
            Map.entry("illusion", 0x6E3FB5),
            Map.entry("freezing", 0x9CDDF5),
            Map.entry("tethering", 0xB08D57),
            Map.entry("siphoning", 0x9E1B32),
            Map.entry("trailing", 0xF2B233),
            Map.entry("mimic", 0x4FBF8A),
            Map.entry("mirage", 0xA7C7E7),
            Map.entry("revive", 0xFFE680));

    /** Every distinct colour, for the shader. */
    public static List<Integer> all() {
        List<Integer> out = new ArrayList<>();
        for (int c : POTIONS.values()) if (!out.contains(c)) out.add(c);
        for (int c : new int[]{CLEANSE, FLASH, KNOCKBACK}) if (!out.contains(c)) out.add(c);
        for (int c : CUSTOM.values()) if (!out.contains(c)) out.add(c);
        out.sort(null);
        return out;
    }
}
