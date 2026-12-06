package dev.tactical.paper.config;

import dev.tactical.engine.config.ConfigNode;
import dev.tactical.paper.shop.ShopDefinition;
import org.bukkit.Material;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A kit ({@code kits/<id>.yml}): identity, the BASE KIT every player of the kit gets at the start of each round,
 * and the kit's own SHOP (the same on every map).
 */
public record KitDefinition(String id, String name, String description, boolean enabled, String iconMaterial,
                            String iconModel, Category category, List<KitItem> baseKit, ShopDefinition shop) {

    /** Row of the kit menu the kit is listed in. */
    public enum Category {
        DEFENSE("Defense", 0x5B8CE6), DAMAGE("Damage", 0xE05A5A), SUPPORT("Support", 0x5BC46B);

        private final String displayName;
        private final int color;

        Category(String displayName, int color) {
            this.displayName = displayName;
            this.color = color;
        }

        /** Tag colour: defense blue, damage red, support green. */
        public int color() {
            return color;
        }

        public String displayName() {
            return displayName;
        }

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * 14: every kit has its own icon (kit_icon_<new name>). 13: the renamed roster (Charger, Initiator, Viper, Phantom / Recon, Radiant, Alchemist, Medic / Warden, Sentinel,
     * Shrouder, Nullifier; same kit ids and files) with new free utility and utility shops: every older kit file is
     * replaced by its new default (backed up first). 12: wooden pickaxe, dagger/sword prices swapped, compound crossbow 2400.
     * 11: the Duelist / Strategist / Guardian roster (12 kits; every older kit file is replaced by its new default, or
     * removed if that kit is gone, backed up first); 9: the new shop (melee daggers -> stone sword, ranged punch bow / crossbows / longbow, absorption 400/700/1000,
     * utility about 750 per kit), every kit starts with a wooden dagger, a bow and 4 arrows; 8: iron pickaxe with Efficiency II in every base kit (base-kit items can have enchantments); 7: melee Stone / Great Sword / Wooden Axe + Sharpness I / Knockback II, Punch II, arrows x6, Marksman bow + crossbow; 6: Stone Great Sword, Longbow, Compound Crossbow in the shops; 5: the kit design (base kits and utility shops); 4: the new kit roster (older files are replaced by the bundled defaults, or removed if that kit was retired;
     * either way backed up first).
     */
    public static final int SCHEMA_VERSION = 14;

    /** Kit files from this version on are migrated in place (keeping prices edited in the kit editor); older ones are replaced. */
    public static final int FIRST_MIGRATABLE = 13;

    /** Files older than {@link #FIRST_MIGRATABLE} are replaced, never migrated: no-op steps keep the chain complete. */
    private static List<dev.tactical.engine.config.ConfigMigration> withPlaceholders(dev.tactical.engine.config.ConfigMigration... real) {
        List<dev.tactical.engine.config.ConfigMigration> out = new ArrayList<>(List.of(real));
        for (int v = 1; v < FIRST_MIGRATABLE; v++) {
            final int from = v;
            out.add(new dev.tactical.engine.config.ConfigMigration() {
                @Override
                public int fromVersion() {
                    return from;
                }

                @Override
                public void migrate(java.util.Map<String, Object> root) {
                }
            });
        }
        return List.copyOf(out);
    }

    /** The kit icon each bundled kit (by id) gets with kits schema 14. */
    private static final java.util.Map<String, String> ICONS = java.util.Map.ofEntries(java.util.Map.entry("vanguard", "charger"),
            java.util.Map.entry("blitz", "initiator"), java.util.Map.entry("fang", "viper"), java.util.Map.entry("phantom", "phantom"),
            java.util.Map.entry("recon", "recon"), java.util.Map.entry("beacon", "radiant"), java.util.Map.entry("alchemist", "alchemist"),
            java.util.Map.entry("pulse", "medic"), java.util.Map.entry("bastion", "warden"), java.util.Map.entry("sentinel", "sentinel"),
            java.util.Map.entry("haze", "shrouder"), java.util.Map.entry("null", "nullifier"));

    /** Files older than {@link #FIRST_MIGRATABLE} are replaced; 13 -> 14 gives the bundled kits their own icons. */
    public static final List<dev.tactical.engine.config.ConfigMigration> MIGRATIONS = withPlaceholders(new dev.tactical.engine.config.ConfigMigration() {
        @Override
        public int fromVersion() {
            return 13;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void migrate(java.util.Map<String, Object> root) {
            String icon = ICONS.get(String.valueOf(root.get("id")));
            if (icon == null) return; // a custom kit: its icon stays
            java.util.Map<String, Object> ic = root.get("icon") instanceof java.util.Map<?, ?> m
                    ? (java.util.Map<String, Object>) m : new java.util.LinkedHashMap<>();
            ic.put("model", "tactical:kit_icon_" + icon);
            root.put("icon", ic);
        }
    });
    public static final Pattern ID = Pattern.compile("[a-z0-9_]{1,32}");

    /**
     * One base-kit item. {@code slot}: hotbar 0-8, inventory 9-35, {@code helmet}, {@code chestplate},
     * {@code leggings}, {@code boots}, {@code offhand}, or {@code auto} (first free slot; armor is worn).
     * Exactly one of {@code material} (vanilla) and {@code item} (custom item id) is set.
     */
    public record KitItem(String slot, String material, String item, int amount, java.util.Map<String, Integer> enchantments) {
        public static final List<String> NAMED_SLOTS = List.of("helmet", "chestplate", "leggings", "boots", "offhand", "auto");

        public KitItem(String slot, String material, String item, int amount) {
            this(slot, material, item, amount, java.util.Map.of());
        }
    }

    public static Optional<KitDefinition> parse(ConfigNode root, String expectedId) {
        int before = root.report().errors().size();
        root.warnUnknownKeys(List.of("schema-version", "id", "name", "description", "enabled", "icon", "category", "base-kit", "shop"));
        String id = root.string("id", expectedId);
        if (!id.equals(expectedId)) root.child("id").error("must match the file name '" + expectedId + "'");
        if (!ID.matcher(id).matches()) root.child("id").error("must be 1-32 chars of a-z, 0-9, _");
        String name = root.string("name", id);
        String description = root.string("description", "");
        boolean enabled = root.bool("enabled", true);
        String icon = root.child("icon").string("material", "iron_sword");
        String iconModel = root.child("icon").has("model") ? root.child("icon").string("model", "") : null;
        Category category = Category.DAMAGE;
        String cat = root.string("category", defaultCategory(id)).toUpperCase(Locale.ROOT);
        try {
            category = Category.valueOf(cat);
        } catch (IllegalArgumentException e) {
            root.child("category").error("must be defense, damage or support");
        }
        List<KitItem> base = new ArrayList<>();
        for (ConfigNode n : root.child("base-kit").list()) {
            n.warnUnknownKeys(List.of("slot", "material", "item", "amount", "enchantments"));
            java.util.Map<String, Integer> enchants = new java.util.LinkedHashMap<>();
            for (var en : n.child("enchantments").children().entrySet()) {
                try {
                    enchants.put(en.getKey().toLowerCase(Locale.ROOT),
                            Math.max(1, Math.min(255, Integer.parseInt(en.getValue().scalar().orElse("1").trim()))));
                } catch (NumberFormatException ex) {
                    en.getValue().error("enchantment level must be a whole number");
                }
            }
            String slot = n.string("slot", "auto").toLowerCase(Locale.ROOT);
            boolean numeric = slot.matches("\\d{1,2}") && Integer.parseInt(slot) <= 35;
            if (!numeric && !KitItem.NAMED_SLOTS.contains(slot)) {
                n.child("slot").error("slot must be 0-35, helmet, chestplate, leggings, boots, offhand or auto");
                continue;
            }
            if (n.has("material") == n.has("item")) {
                n.error("needs exactly one of 'material' (vanilla item) or 'item' (custom item from items/*.yml)");
                continue;
            }
            int amount = n.integer("amount", 1, 1, 64);
            if (n.has("material")) {
                String mat = n.requireString("material");
                Material m = mat == null ? null : Material.matchMaterial(mat);
                if (m == null || !m.isItem()) {
                    n.child("material").error("unknown item '" + mat + "'");
                    continue;
                }
                base.add(new KitItem(slot, m.getKey().asString(), null, amount, java.util.Map.copyOf(enchants)));
            } else {
                String item = n.requireString("item");
                if (item != null) base.add(new KitItem(slot, null, item.toLowerCase(Locale.ROOT), amount));
            }
        }
        ShopDefinition shop = ShopDefinition.parseKitShop(root.child("shop"), id);
        if (root.report().errors().size() > before) return Optional.empty();
        return Optional.of(new KitDefinition(id, name, description, enabled, icon, iconModel, category, List.copyOf(base), shop));
    }

    /** Category of the bundled kits when their file has no {@code category} yet. */
    private static String defaultCategory(String id) {
        return switch (id) {
            case "bastion", "sentinel", "haze", "null" -> "defense";
            case "recon", "beacon", "alchemist", "pulse" -> "support";
            default -> "damage";
        };
    }
}
