package dev.tactical.paper.item;

import dev.tactical.engine.config.ConfigNode;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Material;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * A custom item from {@code items/*.yml}. Today one behaviour type exists, {@code shot}: right-click applies the
 * effects to yourself, left-clicking a player applies them to a teammate (positive shot) or an opponent (negative
 * shot) instead of damaging them. A shot never mixes positive and negative effects.
 */
public record ItemDefinition(String id, String type, Material material, String name, List<String> description,
                             TextColor color, double ringRadius, boolean trail, int cooldownTicks,
                             ItemEffect.Polarity polarity, List<ItemEffect> effects, String model, Throw throwable,
                             Weapon weapon) {

    /**
     * {@code type: weapon}: a vanilla weapon ({@code material}: a sword, axe, bow or crossbow) with its own model and
     * stats. {@code attack-damage} / {@code attack-speed}: the totals shown in the tooltip (0 = the material's own);
     * {@code arrow-damage-bonus}: extra damage per arrow it shoots (2 = one heart); {@code offhand: false}: cannot be
     * held in the offhand; {@code block}: right-click blocks like a 1.8 sword, taking {@code melee} / {@code projectiles}
     * less damage (0.5 = 50%) and {@code knockback} less knockback while blocking.
     */
    /**
     * {@code critical}: false = no critical hits (falling hits deal normal damage). {@code fullChargeTicks} > 0 (bows):
     * drawn at least this long, the arrow flies {@code fullChargeSpeed} times faster and deals {@code fullChargeDamage}.
     */
    public record Weapon(double attackDamage, double attackSpeed, double arrowBonus, boolean offhand, Block block,
                         boolean critical, int fullChargeTicks, double fullChargeDamage, double fullChargeSpeed,
                         java.util.Map<String, Integer> enchantments) {
    }

    public record Block(double melee, double projectiles, double knockback) {
    }

    public boolean isWeapon() {
        return weapon != null;
    }

    /**
     * {@code type: timed_potion} (formerly throwable): thrown like a snowball; the fuse ({@code fuse-ticks}) starts on the first surface or
     * player it hits; left-click primes it ({@code prime-ticks}, also running after the throw); it bursts in
     * {@code radius} blocks and applies its effects to opponents (negative) or teammates (positive) in sight.
     */
    /**
     * How a utility potion is thrown and bursts. {@code impact}: bursts on the first block / player. A lingering potion
     * ({@code cloud} without smoke) bounces once and bursts where it lands. {@code pulses} > 1: the burst repeats every
     * {@code pulseEvery} ticks at {@code intensity} (pulsing potion). {@code stationary}: placed, not thrown.
     */
    public record Throw(int fuseTicks, int primeTicks, double radius, boolean impact, Cloud cloud, int pulses, int pulseEvery,
                        double intensity, Stationary stationary) {
        public Throw(int fuseTicks, int primeTicks, double radius, boolean impact, Cloud cloud) {
            this(fuseTicks, primeTicks, radius, impact, cloud, 1, 0, 1.0, null);
        }

        /** Left-click lights the fuse: timed potions only (not impact, lingering, smoke-less cloud or placed ones). */
        public boolean primable() {
            return !impact && cloud == null && stationary == null;
        }

        /** Lingering: no fuse, it bursts once it has bounced and landed. */
        public boolean burstsOnLanding() {
            return cloud != null && !cloud.smoke();
        }
    }

    /**
     * {@code type: stationary_potion}: right-click to place it; it goes off {@code warning-ticks} (30) after a player it
     * affects (not crouching, in sight) comes within {@code trigger-radius} (3.5), bursting with {@code radius} (5).
     */
    public record Stationary(double triggerRadius, int warningTicks, int charges, int detonateCooldownTicks) {
        public Stationary(double triggerRadius, int warningTicks) {
            this(triggerRadius, warningTicks, 0, 0);
        }

        /**
         * {@code type: detonatable_potion}: placed like a stationary potion, but it never goes off on its own: its owner
         * sets it off with a right-click of the item, {@code charges} times (2); after each detonation but the last the
         * item waits {@code detonate-cooldown-ticks} (600 = 30 s). With a recalling effect it teleports its owner to it.
         */
        public boolean detonatable() {
            return charges > 0;
        }
    }

    public static final String DEFAULT_LINGERING_MODEL = "tactical:timed_lingering";

    /**
     * {@code type: timed_lingering_potion}: a timed potion whose burst leaves a cloud ({@code cloud-radius}, default 2.5,
     * for {@code cloud-ticks}, default 200 = 10 s) that applies the effects to everyone standing in it.
     */
    public record Cloud(double radius, int ticks, boolean smoke) {
    }

    /**
     * {@code type: timed_smoke_potion}: a timed potion whose burst leaves a smoke sphere ({@code cloud-radius}, default
     * 3, for {@code cloud-ticks}, default 300 = 15 s); entering it gives the effects once per player.
     */
    public static final String DEFAULT_SMOKE_MODEL = "tactical:timed_smoke";

    /** {@code type: throwable_potion}: bursts on impact with any block or player (no fuse, no priming). */
    public static final String DEFAULT_IMPACT_MODEL = "tactical:throwable_potion";

    public static final String DEFAULT_THROWABLE_MODEL = "tactical:timed_throwable";

    /** 2: healing items use regeneration instead of instant health. 3: type throwable is now timed_potion. */
    public static final int SCHEMA_VERSION = 23;

    // items/*.yml 1 -> 2 (second entry below): every instant_health potion effect becomes Regeneration III for 5 s (about 4 hearts).
    /** items/*.yml 3 -> 4: per-item colours are dropped, every item uses the shared effect colour ({@link EffectColors}). */
    /**
     * Item ids follow the texture names: {@code _timed_potion} -> {@code _timed_throwable_potion},
     * {@code _lingering_potion} -> {@code _lingering_timed_throwable_potion}, {@code _smoke_potion} ->
     * {@code _smoking_timed_throwable_potion} (and the very first {@code _throwable} -> {@code _timed_throwable_potion}).
     * Returns the new id, or the id itself.
     */
    public static String renamedId(String id) {
        if (id.endsWith("_lingering_potion")) return id.substring(0, id.length() - "_lingering_potion".length()) + "_lingering_timed_throwable_potion";
        if (id.endsWith("_smoke_potion")) return id.substring(0, id.length() - "_smoke_potion".length()) + "_smoking_timed_throwable_potion";
        if (id.endsWith("_timed_potion")) return id.substring(0, id.length() - "_timed_potion".length()) + "_timed_throwable_potion";
        if (id.endsWith("_throwable")) return id.substring(0, id.length() - "_throwable".length()) + "_timed_throwable_potion"; // the first name
        return id;
    }

    public static final List<dev.tactical.engine.config.ConfigMigration> MIGRATIONS = List.of(new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 22;
        }

        /** items/*.yml 22 -> 23: siphoning heals 25% of the damage dealt; a cleansing burst strips opponents' positive effects (texts). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            java.util.Map<List<String>, List<String>> texts = java.util.Map.of(
                    List.of("Opponents in <white>3 blocks</white> are siphoned for <white><duration></white>:",
                            "whoever hurts them heals the damage they deal."),
                    List.of("Opponents in <white>3 blocks</white> are siphoned for <white><duration></white>:",
                            "whoever hurts them heals <white>25%</white> of the damage they deal."),
                    List.of("Removes <white>every effect</white> from teammates", "in <white>3 blocks</white>."),
                    List.of("Removes <white>every effect</white> from teammates in <white>3 blocks</white>",
                            "and <white>every positive effect</white> from opponents."));
            for (Object v : ((java.util.Map<String, Object>) raw).values()) {
                if (v instanceof java.util.Map<?, ?> it && it.get("description") instanceof List<?> d) {
                    List<String> now = d.stream().map(String::valueOf).toList();
                    if (texts.containsKey(now)) ((java.util.Map<String, Object>) it).put("description", new java.util.ArrayList<>(texts.get(now)));
                }
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 21;
        }

        /** items/*.yml 21 -> 22: the regeneration pulsing potion pulses once a second (pulse-ticks 40 -> 20; customised values stay). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (root.get("items") instanceof java.util.Map<?, ?> raw
                    && ((java.util.Map<String, Object>) raw).get("regeneration_pulsing_potion") instanceof java.util.Map<?, ?> r
                    && r.get("pulse-ticks") instanceof Number n && n.intValue() == 40) {
                ((java.util.Map<String, Object>) r).put("pulse-ticks", 20);
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 20;
        }

        /** items/*.yml 20 -> 21: siphoning heals whoever hurts the siphoned player (no more draining): new text. */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            List<String> old = List.of("Opponents in <white>3 blocks</white> lose <white>1</white> heart a second",
                    "for <white><duration></white>; you heal what they lose.");
            for (Object v : ((java.util.Map<String, Object>) raw).values()) {
                if (v instanceof java.util.Map<?, ?> it && it.get("description") instanceof List<?> d
                        && d.stream().map(String::valueOf).toList().equals(old)) {
                    ((java.util.Map<String, Object>) it).put("description", new java.util.ArrayList<>(List.of(
                            "Opponents in <white>3 blocks</white> are siphoned for <white><duration></white>:",
                            "whoever hurts them heals the damage they deal.")));
                }
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 19;
        }

        /**
         * items/*.yml 19 -> 20: the Pocket Wall is 5x4 (was 3x3); the regeneration pulsing potion pulses 3 times, each a
         * slow regeneration, 4 hearts in all (was 5 instant hearts). Customised entries stay.
         */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            java.util.Map<String, Object> items = (java.util.Map<String, Object>) raw;
            // tethering now drags opponents to the centre of the burst for its whole duration
            java.util.Map<List<String>, List<String>> texts = java.util.Map.of(
                    List.of("Opponents in the burst are leashed where it hit", "them for <white><duration></white>: past <white>4 blocks</white> they are pulled back."),
                    List.of("Opponents in the burst are dragged to its centre", "for <white><duration></white> and cannot get more than <white>4 blocks</white> away."),
                    List.of("Place it: leashes opponents nearby for <white><duration></white>", "when one comes close."),
                    List.of("Place it: when an opponent comes close, everyone", "nearby is dragged to it for <white><duration></white>."),
                    List.of("Opponents in <white>3 blocks</white> are leashed where it hit", "them for <white><duration></white>: past <white>4 blocks</white> they are pulled back."),
                    List.of("Opponents in <white>3 blocks</white> are dragged to where it", "burst for <white><duration></white>, never more than <white>4 blocks</white> away."));
            for (Object v : items.values()) {
                if (v instanceof java.util.Map<?, ?> it && it.get("description") instanceof List<?> desc) {
                    List<String> now = desc.stream().map(String::valueOf).toList();
                    if (texts.containsKey(now)) ((java.util.Map<String, Object>) it).put("description", new java.util.ArrayList<>(texts.get(now)));
                }
            }
            if (items.get("pocket_wall") instanceof java.util.Map<?, ?> w && w.get("effects") instanceof List<?> fx) {
                for (Object e : fx) {
                    if (e instanceof java.util.Map<?, ?> em && "pocket_wall".equals(String.valueOf(em.get("type")))
                            && em.get("width") instanceof Number wd && wd.intValue() == 3
                            && em.get("height") instanceof Number ht && ht.intValue() == 3) {
                        ((java.util.Map<String, Object>) em).put("width", 5);
                        ((java.util.Map<String, Object>) em).put("height", 4);
                        ((java.util.Map<String, Object>) w).put("description", new java.util.ArrayList<>(List.of(
                                "A <white>5x4</white> wall of construction blocks appears",
                                "<white>2 blocks</white> in front of you (fills air only).")));
                    }
                }
            }
            if (items.get("regeneration_pulsing_potion") instanceof java.util.Map<?, ?> r && r.get("effects") instanceof List<?> fx
                    && fx.size() == 1 && fx.get(0) instanceof java.util.Map<?, ?> e && "heal".equals(String.valueOf(e.get("type")))) {
                java.util.Map<String, Object> item = (java.util.Map<String, Object>) r;
                java.util.Map<String, Object> regen = new java.util.LinkedHashMap<>();
                regen.put("type", "regeneration");
                regen.put("hearts", 1.333);
                regen.put("duration-ticks", 80);
                item.put("effects", new java.util.ArrayList<>(List.of(regen)));
                item.put("name", "<white>Pulsing Potion of Regeneration");
                item.put("pulses", 3);
                item.put("pulse-ticks", 40);
                item.put("description", new java.util.ArrayList<>(List.of("Pulses <white>3</white> times on teammates nearby, each a slow",
                        "regeneration: <white>4</white> hearts if you stay in all 3.")));
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 18;
        }

        /** items/*.yml 18 -> 19: the Regeneration II pulsing potion heals exactly 5 hearts (5 pulses of 1 heart). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)
                    || !(((java.util.Map<String, Object>) raw).get("regeneration_pulsing_potion") instanceof java.util.Map<?, ?> r)) return;
            java.util.Map<String, Object> item = (java.util.Map<String, Object>) r;
            if (!(item.get("effects") instanceof List<?> fx) || fx.size() != 1 || !(fx.get(0) instanceof java.util.Map<?, ?> e)
                    || !"regeneration".equals(String.valueOf(e.get("effect")))) return; // customised: leave it
            java.util.Map<String, Object> heal = new java.util.LinkedHashMap<>();
            heal.put("type", "heal");
            heal.put("hearts", 1);
            item.put("effects", new java.util.ArrayList<>(List.of(heal)));
            item.put("pulses", 5);
            item.put("intensity", 1.0);
            item.put("description", new java.util.ArrayList<>(List.of("Pulses <white>5</white> times on teammates nearby: <white>1</white> heart",
                    "each, <white>5</white> hearts in total.")));
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 17;
        }

        /** items/*.yml 17 -> 18: the mirage clone lasts 7.5 s (duration-ticks 80 -> 150; customised values stay). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            for (Object v : ((java.util.Map<String, Object>) raw).values()) {
                if (!(v instanceof java.util.Map<?, ?> r) || !(r.get("effects") instanceof List<?> effects)) continue;
                for (Object e : effects) {
                    if (e instanceof java.util.Map<?, ?> em && "mirage".equals(String.valueOf(em.get("type")))
                            && em.get("duration-ticks") instanceof Number n && n.intValue() == 80) {
                        ((java.util.Map<String, Object>) em).put("duration-ticks", 150);
                    }
                }
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 16;
        }

        /**
         * items/*.yml 16 -> 17: glowing and revealing are two effects again. Throwables that reveal get the vanilla
         * Glowing back (10 s, through walls); the Shot of Seeking is the Shot of Revealing.
         */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            java.util.Map<String, Object> items = (java.util.Map<String, Object>) raw;
            if (items.get("seeking_shot") instanceof java.util.Map<?, ?> sk && !items.containsKey("revealing_shot")) {
                java.util.Map<String, Object> shot = (java.util.Map<String, Object>) sk;
                shot.put("name", "<white>Shot of Revealing");
                items.remove("seeking_shot");
                items.put("revealing_shot", shot);
            }
            for (Object v : items.values()) {
                if (!(v instanceof java.util.Map<?, ?> r)) continue;
                java.util.Map<String, Object> item = (java.util.Map<String, Object>) r;
                if (!"throwable_potion".equals(String.valueOf(item.get("type"))) || !(item.get("effects") instanceof List<?> effects)) continue;
                boolean reveals = effects.stream().anyMatch(e -> e instanceof java.util.Map<?, ?> em
                        && List.of("revealing", "seeking", "glowing").contains(String.valueOf(em.get("type"))));
                if (!reveals) continue;
                java.util.Map<String, Object> glow = new java.util.LinkedHashMap<>();
                glow.put("type", "potion");
                glow.put("effect", "glowing");
                glow.put("level", 1);
                glow.put("duration-ticks", 200);
                glow.put("polarity", "negative");
                item.put("effects", new java.util.ArrayList<>(List.of(glow)));
                String radius = item.get("radius") instanceof Number n ? (n.doubleValue() == Math.floor(n.doubleValue())
                        ? String.valueOf(n.intValue()) : String.valueOf(n.doubleValue())) : "3";
                item.put("description", new java.util.ArrayList<>(List.of("Opponents in <white>" + radius + " blocks</white> glow through walls",
                        "for <white><duration></white>.")));
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 15;
        }

        /** items/*.yml 15 -> 16: throwable potions 1 block smaller, pulsing potions 1 block bigger (descriptions too). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            for (Object v : ((java.util.Map<String, Object>) raw).values()) {
                if (!(v instanceof java.util.Map<?, ?> r)) continue;
                java.util.Map<String, Object> item = (java.util.Map<String, Object>) r;
                String type = String.valueOf(item.get("type"));
                double old = item.get("radius") instanceof Number n ? n.doubleValue() : type.equals("pulsing_potion") ? 1.5 : 4.0;
                double now;
                if (type.equals("throwable_potion")) now = Math.max(1, old - 1);
                else if (type.equals("pulsing_potion")) now = old + 1;
                else continue;
                item.put("radius", now);
                if (!(item.get("description") instanceof List<?> lines)) continue;
                List<Object> out = new java.util.ArrayList<>();
                for (Object l : lines) out.add(String.valueOf(l).replace("<white>" + fmt(old) + " blocks</white>", "<white>" + fmt(now) + " blocks</white>"));
                item.put("description", out);
            }
        }

        private static String fmt(double d) {
            return d == Math.floor(d) ? String.valueOf((int) d) : String.valueOf(d);
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 14;
        }

        /** items/*.yml 14 -> 15: the new shop's weapons (Knockback I sword, Punch Bow, 3.5-heart and Multishot crossbows). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            java.util.Map<String, Object> items = (java.util.Map<String, Object>) raw;
            if (!items.containsKey("long_bow") || items.containsKey("punch_bow")) return; // weapons.yml only
            items.put("knockback_wooden_sword", weapon("Wooden Sword (Knockback I)", "wooden_sword", 0, java.util.Map.of("knockback", 1)));
            items.put("punch_bow", weapon("Punch Bow", "bow", 0, java.util.Map.of("punch", 1)));
            items.put("light_crossbow", weapon("Crossbow", "crossbow", -2, java.util.Map.of()));
            items.put("multishot_crossbow", weapon("Multishot Crossbow", "crossbow", -2, java.util.Map.of("multishot", 1)));
        }

        private static java.util.Map<String, Object> weapon(String name, String material, int arrowBonus, java.util.Map<String, Integer> ench) {
            java.util.Map<String, Object> w = new java.util.LinkedHashMap<>();
            w.put("type", "weapon");
            w.put("material", material);
            w.put("name", "<white>" + name);
            w.put("description", new java.util.ArrayList<>());
            if (arrowBonus != 0) w.put("arrow-damage-bonus", arrowBonus);
            if (!ench.isEmpty()) w.put("enchantments", new java.util.LinkedHashMap<>(ench));
            return w;
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 13;
        }

        /**
         * items/*.yml 13 -> 14: the Longbow charges for 2 s to a fast 7.5-heart arrow (no flat bonus); daggers; timed
         * throwables +2.5 blocks, smokes +1 block, pulsing potions 1.5 blocks; flashes 1.5 s (timed) / 2.5 s (throwable);
         * freezing 3.5 s, illusion 7.5 s.
         */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> raw)) return;
            java.util.Map<String, Object> items = (java.util.Map<String, Object>) raw;
            if (items.get("long_bow") instanceof java.util.Map<?, ?> lb) {
                java.util.Map<String, Object> m = (java.util.Map<String, Object>) lb;
                m.remove("arrow-damage-bonus");
                m.put("full-charge-ticks", 40);
                m.put("full-charge-damage", 15);
                m.put("full-charge-speed", 1.4);
                if (!items.containsKey("wooden_dagger")) {
                    items.put("wooden_dagger", dagger("Wooden Dagger", "wooden_sword", "tactical:wooden_dagger"));
                    items.put("stone_dagger", dagger("Stone Dagger", "stone_sword", "tactical:stone_dagger"));
                }
            }
            for (Object v : items.values()) {
                if (!(v instanceof java.util.Map<?, ?> r)) continue;
                java.util.Map<String, Object> item = (java.util.Map<String, Object>) r;
                String type = String.valueOf(item.get("type"));
                if (type.equals("timed_potion") || type.equals("throwable")) {
                    double old = num(item.get("radius"), 5.0);
                    item.put("radius", old + 2.5);
                    describeRadius(item, old, old + 2.5);
                } else if (type.equals("timed_smoke_potion")) {
                    double old = num(item.get("cloud-radius"), 3.0);
                    item.put("cloud-radius", old + 1);
                    describeRadius(item, old, old + 1);
                } else if (type.equals("pulsing_potion")) {
                    describeRadius(item, num(item.get("radius"), 4.0), 1.5);
                    item.put("radius", 1.5);
                }
                if (!(item.get("effects") instanceof List<?> effects)) continue;
                for (Object e : effects) {
                    if (!(e instanceof java.util.Map<?, ?> em)) continue;
                    java.util.Map<String, Object> eff = (java.util.Map<String, Object>) em;
                    String et = String.valueOf(eff.get("type"));
                    if (et.equals("flash")) {
                        if (type.equals("timed_potion") || type.equals("throwable")) eff.put("duration-ticks", 30);
                        else if (type.equals("throwable_potion")) eff.put("duration-ticks", 50);
                    } else if (et.equals("freezing")) {
                        eff.put("duration-ticks", 70);
                    } else if (et.equals("illusion")) {
                        eff.put("duration-ticks", 150);
                    }
                }
            }
        }

        /** "<white>5 blocks</white>" in the description becomes the new radius. */
        @SuppressWarnings("unchecked")
        private static void describeRadius(java.util.Map<String, Object> item, double from, double to) {
            if (!(item.get("description") instanceof List<?> lines)) return;
            List<Object> out = new java.util.ArrayList<>();
            for (Object l : lines) {
                String t = String.valueOf(l);
                t = t.replace("<white>" + fmt(from) + " blocks</white>", "<white>" + fmt(to) + " blocks</white>")
                        .replace("<white>" + fmt(from) + " block</white>", "<white>" + fmt(to) + " block</white>");
                out.add(t);
            }
            item.put("description", out);
        }

        private static String fmt(double d) {
            return d == Math.floor(d) ? String.valueOf((int) d) : String.valueOf(d);
        }

        private static double num(Object o, double def) {
            return o instanceof Number n ? n.doubleValue() : def;
        }

        private static java.util.Map<String, Object> dagger(String name, String material, String model) {
            java.util.Map<String, Object> d = new java.util.LinkedHashMap<>();
            d.put("type", "weapon");
            d.put("material", material);
            d.put("name", "<white>" + name);
            d.put("description", new java.util.ArrayList<>());
            d.put("model", model);
            d.put("critical", false);
            return d;
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 12;
        }

        /** items/*.yml 12 -> 13: lingering potions have no fuse any more ("Timed Lingering Potion" -> "Lingering Potion"). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (Object v : items.values()) {
                if (!(v instanceof java.util.Map<?, ?> raw) || !"timed_lingering_potion".equals(String.valueOf(raw.get("type")))) continue;
                java.util.Map<String, Object> item = (java.util.Map<String, Object>) raw;
                item.remove("fuse-ticks");
                if (item.get("name") instanceof String n) item.put("name", n.replace("Timed Lingering", "Lingering"));
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 11;
        }

        /**
         * items/*.yml 11 -> 12: glowing throwables (a negative glowing potion effect) reveal instead: opponents within
         * 15 blocks of the burst, not behind blocks, glow for the thrower's team for 1 s and again 5 s later.
         */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (Object v : items.values()) {
                if (!(v instanceof java.util.Map<?, ?> raw) || !(raw.get("effects") instanceof List<?> effects)) continue;
                java.util.Map<String, Object> item = (java.util.Map<String, Object>) raw;
                if (!"throwable_potion".equals(String.valueOf(item.get("type")))) continue;
                boolean glowing = effects.stream().anyMatch(e -> e instanceof java.util.Map<?, ?> em
                        && "potion".equals(String.valueOf(em.get("type"))) && "glowing".equals(String.valueOf(em.get("effect"))));
                if (!glowing) continue;
                java.util.Map<String, Object> reveal = new java.util.LinkedHashMap<>();
                reveal.put("type", "revealing");
                reveal.put("radius", 15);
                item.put("effects", new java.util.ArrayList<>(List.of(reveal)));
                item.put("description", new java.util.ArrayList<>(List.of("Opponents within <white>15 blocks</white> of the burst (not",
                        "behind walls) glow for your team for <white>1s</white>, and", "again <white>5s</white> later.")));
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 10;
        }

        /** items/*.yml 10 -> 11: Mining Fatigue is replaced by the custom Weakness effect (-25% damage, -75% mining). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (Object v : items.values()) {
                if (!(v instanceof java.util.Map<?, ?> raw) || !(raw.get("effects") instanceof List<?> effects)) continue;
                java.util.Map<String, Object> item = (java.util.Map<String, Object>) raw;
                boolean changed = false;
                List<Object> out = new java.util.ArrayList<>();
                for (Object e : effects) {
                    if (e instanceof java.util.Map<?, ?> em && "potion".equals(String.valueOf(em.get("type")))
                            && "mining_fatigue".equals(String.valueOf(em.get("effect")))) {
                        java.util.Map<String, Object> w = new java.util.LinkedHashMap<>();
                        w.put("type", "weakness");
                        w.put("duration-ticks", em.get("duration-ticks") instanceof Number n ? n : 160);
                        out.add(w);
                        changed = true;
                    } else {
                        out.add(e);
                    }
                }
                if (!changed) continue;
                item.put("effects", out);
                if (item.get("name") instanceof String n) item.put("name", n.replace("Mining Fatigue", "Weakness"));
                item.put("description", new java.util.ArrayList<>(List.of("Opponents it hits deal <white>25%</white> less damage",
                        "and mine <white>75%</white> slower for <white><duration></white>.")));
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 9;
        }

        /**
         * items/*.yml 9 -> 10: the Splash Potion of Harming is a vanilla splash potion; the invisibility shot lasts 3 s
         * and ends when you are hit.
         */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            if (items.get("harming_throwable_potion") instanceof java.util.Map<?, ?> h) {
                java.util.Map<String, Object> m = (java.util.Map<String, Object>) h;
                m.put("type", "potion");
                m.put("material", "splash_potion");
                m.remove("radius");
                m.put("description", new java.util.ArrayList<>(List.of("Deals up to <white>3 hearts</white> to opponents it",
                        "splashes (less further from the impact).")));
            }
            if (items.get("invisibility_shot") instanceof java.util.Map<?, ?> inv) {
                java.util.Map<String, Object> m = (java.util.Map<String, Object>) inv;
                if (m.get("effects") instanceof List<?> effects) {
                    for (Object e : effects) {
                        if (e instanceof java.util.Map<?, ?> em && em.containsKey("duration-ticks")) {
                            ((java.util.Map<String, Object>) em).put("duration-ticks", 60);
                        }
                    }
                }
                m.put("description", new java.util.ArrayList<>(List.of("Turn invisible for <white><duration></white>; opponents",
                        "do not see your armour. Getting hit", "makes you visible again.")));
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 8;
        }

        /** items/*.yml 8 -> 9: the Longbow and Compound Crossbow lose their extra lines (the damage line says it). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (String id : List.of("long_bow", "compound_crossbow")) {
                if (items.get(id) instanceof java.util.Map<?, ?> m) ((java.util.Map<String, Object>) m).put("description", new java.util.ArrayList<>());
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 7;
        }

        /** items/*.yml 7 -> 8: drinkable potions last 45 s; the invisibility shot 4 s and it hides armour. */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            java.util.Map<String, Integer> durations = java.util.Map.of("speed_potion", 900, "jump_boost_potion", 900,
                    "invisibility_shot", 80);
            for (java.util.Map.Entry<String, Integer> d : durations.entrySet()) {
                if (!(items.get(d.getKey()) instanceof java.util.Map<?, ?> item)) continue;
                if (item.get("effects") instanceof List<?> effects) {
                    for (Object e : effects) {
                        if (e instanceof java.util.Map<?, ?> em && em.containsKey("duration-ticks")) {
                            ((java.util.Map<String, Object>) em).put("duration-ticks", d.getValue());
                        }
                    }
                }
                if (d.getKey().equals("invisibility_shot")) {
                    ((java.util.Map<String, Object>) item).put("description",
                            List.of("Turn invisible for <white><duration></white>; opponents", "do not see your armour either."));
                }
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 6;
        }

        /**
         * items/*.yml 6 -> 7: the Speed / Jump Boost potions are real drinkable potions (type potion, vanilla bottle);
         * the Stone Great Sword deals 4.5 and blocks 33% of melee damage.
         */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (String id : List.of("speed_potion", "jump_boost_potion")) {
                if (items.get(id) instanceof java.util.Map<?, ?> m && "shot".equals(String.valueOf(m.get("type")))) {
                    java.util.Map<String, Object> it = (java.util.Map<String, Object>) m;
                    it.put("type", "potion");
                    it.remove("trail");
                    it.remove("model");
                }
            }
            if (items.get("stone_great_sword") instanceof java.util.Map<?, ?> gs) {
                java.util.Map<String, Object> it = (java.util.Map<String, Object>) gs;
                it.put("attack-damage", 4.5);
                if (it.get("block") instanceof java.util.Map<?, ?> b) ((java.util.Map<String, Object>) b).put("melee", 0.33);
                it.put("description", List.of("Right-click to block: <white>33%</white> less melee and",
                        "<white>33%</white> less arrow damage, <white>75%</white> less knockback."));
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 5;
        }

        /** items/*.yml 5 -> 6: the Compound Crossbow no longer deals extra arrow damage. */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            if (!(items.get("compound_crossbow") instanceof java.util.Map<?, ?> cb)) return;
            java.util.Map<String, Object> c = (java.util.Map<String, Object>) cb;
            c.remove("arrow-damage-bonus");
            c.put("description", List.of("A lighter crossbow.", "Cannot be held in the offhand."));
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 4;
        }

        /** items/*.yml 4 -> 5: ids renamed after the textures (see {@link #renamedId}). */
        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<?, ?> e : items.entrySet()) {
                String id = String.valueOf(e.getKey());
                String nid = renamedId(id);
                out.put(items.containsKey(nid) && !nid.equals(id) ? id : nid, e.getValue());
            }
            root.put("items", out);
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 3;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (Object o : items.values()) {
                if (o instanceof java.util.Map<?, ?> item) ((java.util.Map<String, Object>) item).remove("color");
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 2;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (Object o : items.values()) {
                if (o instanceof java.util.Map<?, ?> item && "throwable".equals(String.valueOf(item.get("type")))) {
                    ((java.util.Map<String, Object>) item).put("type", "timed_potion");
                }
            }
        }
    }, new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 1;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            if (!(root.get("items") instanceof java.util.Map<?, ?> items)) return;
            for (Object o : items.values()) {
                if (!(o instanceof java.util.Map<?, ?> item)) continue;
                java.util.Map<String, Object> it = (java.util.Map<String, Object>) item;
                boolean changed = false;
                if (it.get("effects") instanceof List<?> effects) {
                    for (Object e : effects) {
                        if (!(e instanceof java.util.Map<?, ?> em)) continue;
                        java.util.Map<String, Object> eff = (java.util.Map<String, Object>) em;
                        Object name = eff.get("effect");
                        if (name != null && (name.toString().equalsIgnoreCase("instant_health")
                                || name.toString().equalsIgnoreCase("minecraft:instant_health"))) {
                            eff.put("effect", "regeneration");
                            eff.put("level", 3);
                            eff.put("duration-ticks", 100);
                            changed = true;
                        }
                    }
                }
                if (changed && it.get("name") instanceof String n && n.contains("Healing")) {
                    it.put("name", n.replace("Healing", "Regeneration"));
                }
                if (changed && it.get("description") instanceof List<?> desc && desc.size() == 1
                        && desc.get(0).toString().startsWith("Instantly heal")) {
                    it.put("description", List.of("Regenerate <white>4</white> hearts over <white><duration></white>."));
                }
            }
        }
    });

    /** Item model of potion shots unless {@code model} says otherwise: liquid tinted with the shot colour + bottle. */
    public static final String DEFAULT_SHOT_MODEL = "tactical:shot";

    public static final List<String> TYPES = List.of("shot", "timed_potion", "throwable_potion", "timed_lingering_potion",
            "timed_smoke_potion", "weapon", "potion", "pulsing_potion", "stationary_potion", "detonatable_potion");

    public ItemCategory category() {
        return weapon != null ? ItemCategory.WEAPON : ItemCategory.UTILITY;
    }

    /** Longest effect duration (for the particle trail and the {@code <duration>} lore placeholder). */
    public int durationTicks() {
        return effects.stream().mapToInt(ItemEffect::durationTicks).max().orElse(0);
    }

    /** Parses every item in one {@code items/<file>.yml} ({@code items: { <id>: {...} }}). */
    public static Optional<Map<String, ItemDefinition>> parseFile(ConfigNode root) {
        int before = root.report().errors().size();
        root.warnUnknownKeys(List.of("schema-version", "items"));
        Map<String, ItemDefinition> out = new LinkedHashMap<>();
        for (Map.Entry<String, ConfigNode> e : root.child("items").children().entrySet()) {
            parse(e.getKey(), e.getValue()).ifPresent(d -> out.put(d.id(), d));
        }
        if (root.report().errors().size() > before) return Optional.empty();
        return Optional.of(out);
    }

    static Optional<ItemDefinition> parse(String id, ConfigNode n) {
        n.warnUnknownKeys(List.of("type", "material", "name", "description", "color", "ring-radius", "trail",
                "cooldown-ticks", "effects", "model", "fuse-ticks", "prime-ticks", "radius", "cloud-radius", "cloud-ticks",
                "pulses", "pulse-ticks", "intensity", "trigger-radius", "warning-ticks", "charges", "detonate-cooldown-ticks", "critical", "full-charge-ticks", "enchantments",
                "full-charge-damage", "full-charge-speed",
                "attack-damage", "attack-speed", "arrow-damage-bonus", "offhand", "block"));
        if (!id.matches("[a-z0-9_]{1,64}")) {
            n.error("item id '" + id + "' must be 1-64 chars of a-z, 0-9, _");
            return Optional.empty();
        }
        String type = n.string("type", "shot").toLowerCase(Locale.ROOT);
        if (type.equals("throwable")) type = "timed_potion"; // its old name
        if (!TYPES.contains(type)) {
            n.child("type").error("unknown item type '" + type + "' (known: " + String.join(", ", TYPES) + ")");
            return Optional.empty();
        }
        String matName = n.string("material", "potion");
        Material material = Material.matchMaterial(matName);
        if (material == null || !material.isItem()) {
            n.child("material").error("unknown item '" + matName + "'");
            return Optional.empty();
        }
        if (type.equals("weapon")) {
            Block block = null;
            if (n.has("block")) {
                ConfigNode b = n.child("block");
                b.warnUnknownKeys(List.of("melee", "projectiles", "knockback"));
                block = new Block(b.number("melee", 0.5, 0, 1), b.number("projectiles", 0.33, 0, 1), b.number("knockback", 0.75, 0, 1));
            }
            Weapon w = new Weapon(n.number("attack-damage", 0, 0, 100), n.number("attack-speed", 0, 0, 20),
                    n.number("arrow-damage-bonus", 0, -20, 40), n.bool("offhand", true), block, n.bool("critical", true),
                    n.integer("full-charge-ticks", 0, 0, 20 * 10), n.number("full-charge-damage", 0, 0, 100),
                    n.number("full-charge-speed", 1.0, 0.5, 3.0), enchantments(n.child("enchantments")));
            return Optional.of(new ItemDefinition(id, type, material, n.string("name", id), n.stringList("description"),
                    TextColor.color(0xFFFFFF), 0.8, false, 0, ItemEffect.Polarity.POSITIVE, List.of(), model(n, material, type),
                    null, w));
        }
        List<ItemEffect> effects = new ArrayList<>();
        for (ConfigNode en : n.child("effects").list()) ItemEffects.parse(en).ifPresent(effects::add);
        if (effects.isEmpty()) {
            n.error("a " + type + " needs at least one effect");
            return Optional.empty();
        }
        // the shared effect colour (EffectColors) unless the item sets its own
        TextColor color = EffectColors.of(effects.get(0));
        if (n.has("color")) {
            String colorText = n.string("color", "");
            color = TextColor.fromHexString(colorText.startsWith("#") ? colorText : "#" + colorText);
            if (color == null) {
                n.child("color").error("colour must look like #3fd6e0");
                return Optional.empty();
            }
        }
        ItemEffect.Polarity polarity = effects.get(0).polarity();
        if (effects.stream().anyMatch(x -> x.polarity() != polarity)) {
            n.child("effects").error("a " + type + " cannot mix positive and negative effects");
            return Optional.empty();
        }
        return Optional.of(new ItemDefinition(id, type, material, n.string("name", id), n.stringList("description"), color,
                n.number("ring-radius", 0.8, 0.2, 4.0), n.bool("trail", true), n.integer("cooldown-ticks", 20, 0, 20 * 60),
                polarity, List.copyOf(effects), model(n, material, type),
                type.equals("timed_potion") || type.equals("timed_lingering_potion") || type.equals("timed_smoke_potion")
                        ? new Throw(n.integer("fuse-ticks", 40, 1, 20 * 30),
                        n.integer("prime-ticks", 100, 1, 20 * 60), n.number("radius", 7.5, 0.5, 32), false,
                        type.equals("timed_lingering_potion")
                                ? new Cloud(n.number("cloud-radius", 2.5, 0.5, 16), n.integer("cloud-ticks", 200, 20, 20 * 60), false)
                                : type.equals("timed_smoke_potion")
                                ? new Cloud(n.number("cloud-radius", 4.0, 1.0, 8), n.integer("cloud-ticks", 300, 20, 20 * 60), true)
                                : null)
                        : type.equals("throwable_potion") ? new Throw(0, 0, n.number("radius", 3.0, 0.5, 32), true, null)
                        : type.equals("pulsing_potion") ? new Throw(0, 0, n.number("radius", 2.5, 0.5, 32), true, null,
                                n.integer("pulses", 4, 1, 40), n.integer("pulse-ticks", 20, 1, 200), n.number("intensity", 0.66, 0.05, 1), null)
                        : type.equals("stationary_potion") ? new Throw(0, 0, n.number("radius", 5.0, 0.5, 32), true, null, 1, 0, 1.0,
                                new Stationary(n.number("trigger-radius", 3.5, 0.5, 16), n.integer("warning-ticks", 30, 0, 200)))
                        : type.equals("detonatable_potion") ? new Throw(0, 0, n.number("radius", 5.0, 0.5, 32), true, null, 1, 0, 1.0,
                                new Stationary(0, 0, n.integer("charges", 2, 1, 10), n.integer("detonate-cooldown-ticks", 600, 0, 20 * 300)))
                        : null,
                null));
    }

    /** {@code enchantments: { knockback: 1 }} on a weapon (it is its own item, e.g. the Punch Bow). */
    private static java.util.Map<String, Integer> enchantments(ConfigNode n) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, ConfigNode> e : n.children().entrySet()) {
            String key = e.getKey().toLowerCase(Locale.ROOT).replace("minecraft:", "");
            if (org.bukkit.Registry.ENCHANTMENT.get(org.bukkit.NamespacedKey.minecraft(key)) == null) {
                e.getValue().error("unknown enchantment '" + key + "'");
                continue;
            }
            out.put(key, e.getValue().scalar().map(v -> {
                try {
                    return Math.max(1, Math.min(10, Integer.parseInt(v.trim())));
                } catch (NumberFormatException ex) {
                    return 1;
                }
            }).orElse(1));
        }
        return java.util.Map.copyOf(out);
    }

    /** {@code model}: an item model id, or "none" for the material's own look; default tactical:shot for potions. */
    private static String model(ConfigNode n, Material material, String type) {
        boolean potion = material == Material.POTION || material == Material.SPLASH_POTION || material == Material.LINGERING_POTION;
        String def = !potion || type.equals("potion") ? "none" : type.equals("timed_potion") ? DEFAULT_THROWABLE_MODEL
                : type.equals("timed_lingering_potion") ? DEFAULT_LINGERING_MODEL
                : type.equals("timed_smoke_potion") ? DEFAULT_SMOKE_MODEL
                : type.equals("pulsing_potion") ? "tactical:pulsing_potion"
                : type.equals("stationary_potion") ? "tactical:stationary_potion"
                : type.equals("detonatable_potion") ? "tactical:detonatable_potion"
                : type.equals("throwable_potion") ? DEFAULT_IMPACT_MODEL : DEFAULT_SHOT_MODEL;
        String m = n.string("model", def).trim().toLowerCase(Locale.ROOT);
        if (m.equals("none") || m.isEmpty()) return null;
        if (net.kyori.adventure.key.Key.parseable(m)) return m;
        n.child("model").error("not a valid item model id: '" + m + "'");
        return null;
    }
}
