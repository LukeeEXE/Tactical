package dev.tactical.paper.kit;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.config.KitDefinition;
import dev.tactical.paper.gui.Menu;
import dev.tactical.paper.gui.MenuService;
import dev.tactical.paper.gui.MenuView;
import dev.tactical.paper.item.ItemService;
import dev.tactical.paper.shop.MatchShop;
import dev.tactical.paper.shop.ShopDefinition;
import dev.tactical.paper.shop.ShopEntry;
import dev.tactical.paper.shop.ShopService;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * In-game editors for kits ({@code /game kits}): a list of every kit; a kit's editor (enabled, category, base kit taken
 * from your hotbar) and its shop price editor (price, max buys, enabled per entry). Nothing changes until Save: it
 * writes {@code kits/<id>.yml} and reloads the kits (live shops pick the new prices up at once).
 */
public final class KitEditor {

    public static final String PERMISSION = "tactical.admin.kits";

    private final ConfigService config;
    private final MenuService menus;
    private final ItemService items;
    private final ShopService shops;

    public KitEditor(ConfigService config, MenuService menus, ItemService items, ShopService shops) {
        this.config = config;
        this.menus = menus;
        this.items = items;
        this.shops = shops;
    }

    public void attach(LiteralArgumentBuilder<CommandSourceStack> root) {
        root.then(Commands.literal("kits").requires(s -> s.getSender().hasPermission(PERMISSION) && s.getExecutor() instanceof Player)
                .executes(ctx -> {
                    menus.open((Player) ctx.getSource().getExecutor(), new KitList());
                    return 1;
                })
                .then(Commands.argument("kit", StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            config.kits().keySet().forEach(b::suggest);
                            return b.buildFuture();
                        })
                        .executes(ctx -> {
                            KitDefinition k = config.kits().get(StringArgumentType.getString(ctx, "kit"));
                            if (k == null) {
                                ctx.getSource().getSender().sendMessage(Component.text("No such kit.", NamedTextColor.RED));
                                return 0;
                            }
                            menus.open((Player) ctx.getSource().getExecutor(), new KitMenu(k));
                            return 1;
                        })));
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Integer> enchantsOf(ItemStack it) {
        Map<String, Integer> out = new LinkedHashMap<>();
        it.getEnchantments().forEach((e, lvl) -> out.put(e.getKey().getKey(), lvl));
        return out;
    }

    private static ItemStack button(Material m, String name, TextColor color, String... lore) {
        ItemStack i = new ItemStack(m);
        i.editMeta(meta -> {
            meta.displayName(Component.text(name, color).decoration(TextDecoration.ITALIC, false));
            List<Component> l = new ArrayList<>();
            for (String s : lore) l.add(Component.text(s, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
            meta.lore(l);
        });
        return i;
    }

    private static ItemStack withLore(ItemStack base, List<Component> lore) {
        ItemStack i = base == null ? new ItemStack(Material.BARRIER) : base.clone();
        List<Component> l = new ArrayList<>();
        if (i.lore() != null) l.addAll(i.lore());
        if (!l.isEmpty()) l.add(Component.empty());
        for (Component c : lore) l.add(c.decoration(TextDecoration.ITALIC, false));
        i.lore(l);
        return i;
    }

    private static void ok(Player p) {
        p.playSound(p, Sound.UI_BUTTON_CLICK, 0.6f, 1.4f);
    }

    /** Writes the changes into kits/<id>.yml (comments kept) and reloads the kits; tells the admin about errors. */
    private void save(Player p, String kitId, java.util.function.Consumer<YamlConfiguration> change) {
        File f = config.root().resolve("kits").resolve(kitId + ".yml").toFile();
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        change.accept(y);
        try {
            y.save(f);
        } catch (java.io.IOException e) {
            p.sendMessage(Component.text("Could not save " + f.getName() + ": " + e.getMessage(), NamedTextColor.RED));
            return;
        }
        var report = config.reload(ConfigService.Target.KITS);
        if (report.errors().isEmpty()) {
            p.sendMessage(Component.text("Saved kits/" + kitId + ".yml.", NamedTextColor.GREEN));
            p.playSound(p, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
        } else {
            p.sendMessage(Component.text("Saved, but the kits reported errors: " + report.errors(), NamedTextColor.RED));
        }
    }

    // ------------------------------------------------------------------ kit list

    private final class KitList extends Menu {
        @Override
        public String permission() {
            return PERMISSION;
        }

        @Override
        public Component title(Player viewer) {
            return Component.text("Kits");
        }

        @Override
        public void render(Player viewer, MenuView view) {
            int slot = 0;
            for (KitDefinition k : config.kits().values()) {
                if (slot >= 45) break;
                ItemStack icon = button(k.iconModel() != null || Material.matchMaterial(k.iconMaterial()) == null ? Material.PAPER
                                : Material.matchMaterial(k.iconMaterial()), k.name(), TextColor.color(k.category().color()),
                        k.category().displayName() + (k.enabled() ? "" : " (disabled)"), "Click to edit");
                if (k.iconModel() != null) icon.setData(io.papermc.paper.datacomponent.DataComponentTypes.ITEM_MODEL,
                        net.kyori.adventure.key.Key.key(k.iconModel()));
                view.set(slot++, icon, click -> menus.open(viewer, new KitMenu(k)));
            }
        }
    }

    // ------------------------------------------------------------------ kit editor

    private final class KitMenu extends Menu {
        private final String id;
        private boolean enabled;
        private KitDefinition.Category category;
        private List<KitDefinition.KitItem> baseKit;
        private boolean dirty;

        KitMenu(KitDefinition k) {
            this.id = k.id();
            this.enabled = k.enabled();
            this.category = k.category();
            this.baseKit = new ArrayList<>(k.baseKit());
        }

        @Override
        public String permission() {
            return PERMISSION;
        }

        @Override
        public Component title(Player viewer) {
            KitDefinition k = config.kits().get(id);
            return Component.text("Edit kit: " + (k == null ? id : k.name()) + (dirty ? " *" : ""));
        }

        @Override
        public void render(Player viewer, MenuView view) {
            view.set(1, button(enabled ? Material.LIME_DYE : Material.GRAY_DYE, enabled ? "Enabled" : "Disabled",
                    enabled ? NamedTextColor.GREEN : NamedTextColor.RED, "Click to toggle"), c -> {
                enabled = !enabled;
                dirty = true;
                ok(viewer);
            });
            view.set(3, button(Material.NAME_TAG, "Category: " + category.displayName(), TextColor.color(category.color()),
                    "Click to change (kit menu row)"), c -> {
                KitDefinition.Category[] all = KitDefinition.Category.values();
                category = all[(category.ordinal() + 1) % all.length];
                dirty = true;
                ok(viewer);
            });
            view.set(5, button(Material.GOLD_INGOT, "Shop prices", NamedTextColor.GOLD, "Prices, max buys and entries", "of this kit's shop"), c -> {
                KitDefinition k = config.kits().get(id);
                if (k != null) menus.open(viewer, new PriceMenu(k, this));
            });
            view.set(7, button(Material.ARROW, "Back to all kits", NamedTextColor.WHITE), c -> menus.open(viewer, new KitList()));
            // base kit: hotbar slots 0-8 in row 2; other slots (armour, offhand, inventory, auto) in row 3
            view.set(13, button(Material.CHEST, "Base kit", NamedTextColor.WHITE, "Given at the start of every round.",
                    "Row below: hotbar slots 1-9; the row under it: other slots."));
            int other = 27;
            for (KitDefinition.KitItem ki : baseKit) {
                ItemStack shown = stack(ki);
                List<Component> lore = List.of(Component.text("slot: " + ki.slot(), NamedTextColor.DARK_GRAY));
                if (ki.slot().matches("\\d") && Integer.parseInt(ki.slot()) <= 8) {
                    view.set(18 + Integer.parseInt(ki.slot()), withLore(shown, lore));
                } else if (other <= 35) {
                    view.set(other++, withLore(shown, lore));
                }
            }
            view.set(46, button(Material.HOPPER, "Load base kit into my hotbar", NamedTextColor.AQUA,
                    "Replaces your hotbar with the base kit,", "so you can rearrange or change it."), c -> {
                for (int s = 0; s < 9; s++) viewer.getInventory().setItem(s, null);
                for (KitDefinition.KitItem ki : baseKit) {
                    if (ki.slot().matches("\\d") && Integer.parseInt(ki.slot()) <= 8) {
                        viewer.getInventory().setItem(Integer.parseInt(ki.slot()), stack(ki));
                    }
                }
                ok(viewer);
            });
            view.set(48, button(Material.ANVIL, "Set base kit from my hotbar", NamedTextColor.YELLOW,
                    "Hotbar slots 1-9 become the base kit's", "hotbar (other slots stay as they are)."), c -> {
                List<KitDefinition.KitItem> next = new ArrayList<>();
                for (KitDefinition.KitItem ki : baseKit) {
                    if (!(ki.slot().matches("\\d") && Integer.parseInt(ki.slot()) <= 8)) next.add(ki);
                }
                for (int s = 0; s < 9; s++) {
                    ItemStack it = viewer.getInventory().getItem(s);
                    if (it == null || it.getType().isAir()) continue;
                    String custom = items.idOf(it).orElse(null);
                    next.add(custom != null ? new KitDefinition.KitItem(String.valueOf(s), null, custom, it.getAmount())
                            : new KitDefinition.KitItem(String.valueOf(s), it.getType().getKey().getKey(), null, it.getAmount(),
                            enchantsOf(it)));
                }
                baseKit = next;
                dirty = true;
                ok(viewer);
            });
            view.set(50, button(dirty ? Material.EMERALD_BLOCK : Material.EMERALD, "Save", NamedTextColor.GREEN,
                    dirty ? "Unsaved changes" : "No changes"), c -> {
                List<Map<String, Object>> kitList = new ArrayList<>();
                for (KitDefinition.KitItem ki : baseKit) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("slot", ki.slot().matches("\\d+") ? Integer.parseInt(ki.slot()) : ki.slot());
                    if (ki.item() != null) m.put("item", ki.item());
                    else m.put("material", ki.material().replace("minecraft:", ""));
                    if (ki.amount() > 1) m.put("amount", ki.amount());
                    if (!ki.enchantments().isEmpty()) m.put("enchantments", new LinkedHashMap<>(ki.enchantments()));
                    kitList.add(m);
                }
                save(viewer, id, y -> {
                    y.set("enabled", enabled);
                    y.set("category", category.id());
                    y.set("base-kit", kitList);
                });
                dirty = false;
            });
            view.set(52, button(Material.BARRIER, "Discard changes", NamedTextColor.RED), c -> {
                KitDefinition k = config.kits().get(id);
                if (k != null) menus.open(viewer, new KitMenu(k));
            });
        }

        private ItemStack stack(KitDefinition.KitItem ki) {
            if (ki.item() != null) return items.create(ki.item(), ki.amount()).orElse(button(Material.BARRIER, "Unknown item " + ki.item(), NamedTextColor.RED));
            Material m = Material.matchMaterial(ki.material());
            return m == null ? button(Material.BARRIER, "Unknown " + ki.material(), NamedTextColor.RED)
                    : MatchShop.prepare(new ItemStack(m, Math.max(1, ki.amount())));
        }
    }

    // ------------------------------------------------------------------ shop price editor

    private final class PriceMenu extends Menu {
        private final KitDefinition kit;
        private final Menu back;
        private final Map<String, int[]> edits = new LinkedHashMap<>(); // entry -> {price, max, enabled}

        PriceMenu(KitDefinition kit, Menu back) {
            this.kit = kit;
            this.back = back;
            for (ShopEntry e : kit.shop().entries().values()) edits.put(e.id(), new int[]{e.price(), e.maxCarry(), e.enabled() ? 1 : 0});
        }

        @Override
        public String permission() {
            return PERMISSION;
        }

        @Override
        public Component title(Player viewer) {
            return Component.text("Shop prices: " + kit.name());
        }

        @Override
        public void render(Player viewer, MenuView view) {
            int[] rowStart = {0, 9, 18, 27, 36};
            ShopDefinition.Category[] cats = {ShopDefinition.Category.MELEE, ShopDefinition.Category.UTILITY,
                    ShopDefinition.Category.RANGED, ShopDefinition.Category.ABSORPTION, ShopDefinition.Category.ARROWS};
            for (int r = 0; r < cats.length; r++) {
                view.set(rowStart[r] + 8, button(Material.PAPER, cats[r].display, NamedTextColor.WHITE, "Row: " + cats[r].display));
                int slot = rowStart[r];
                for (ShopEntry e : kit.shop().entries(cats[r])) {
                    if (slot >= rowStart[r] + 7) break;
                    int[] v = edits.get(e.id());
                    ItemStack base = e.kind() == ShopEntry.Kind.ITEM ? shops.createItem(e, 1)
                            : new ItemStack(e.kind() == ShopEntry.Kind.ENCHANT ? Material.ENCHANTED_BOOK : Material.GOLDEN_APPLE);
                    if (base == null) base = new ItemStack(Material.BARRIER);
                    base.editMeta(m -> m.displayName(Component.text(e.name(), NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false)));
                    boolean changed = v[0] != e.price() || v[1] != e.maxCarry() || (v[2] == 1) != e.enabled();
                    view.set(slot++, withLore(base, List.of(
                            Component.text("Price: $" + String.format("%,d", v[0]), NamedTextColor.GOLD),
                            Component.text("Max buys: " + v[1], NamedTextColor.GRAY),
                            Component.text(v[2] == 1 ? "Enabled" : "Disabled", v[2] == 1 ? NamedTextColor.GREEN : NamedTextColor.RED),
                            changed ? Component.text("(changed)", NamedTextColor.YELLOW) : Component.empty(),
                            Component.text("Left / right-click: +$50 / -$50", NamedTextColor.DARK_GRAY),
                            Component.text("Shift-left: max buys +1 (back to 1 after 10)", NamedTextColor.DARK_GRAY),
                            Component.text("Shift-right: enable / disable", NamedTextColor.DARK_GRAY))), click -> {
                        if (click == ClickType.LEFT) v[0] += 50;
                        else if (click == ClickType.RIGHT) v[0] = Math.max(0, v[0] - 50);
                        else if (click == ClickType.SHIFT_LEFT) v[1] = v[1] >= 10 ? 1 : v[1] + 1;
                        else if (click == ClickType.SHIFT_RIGHT) v[2] = 1 - v[2];
                        ok(viewer);
                    });
                }
            }
            view.set(45, button(Material.ARROW, "Back to the kit", NamedTextColor.WHITE), c -> menus.open(viewer, back));
            view.set(49, button(Material.EMERALD, "Save prices", NamedTextColor.GREEN), c -> {
                save(viewer, kit.id(), y -> {
                    for (ShopEntry e : kit.shop().entries().values()) {
                        int[] v = edits.get(e.id());
                        String path = "shop." + e.category() + "." + e.id();
                        y.set(path + ".price", v[0]);
                        if (e.kind() != ShopEntry.Kind.ABSORPTION) y.set(path + ".max", v[1]);
                        y.set(path + ".enabled", v[2] == 1 ? null : false); // only written when disabled
                    }
                });
            });
            view.set(53, button(Material.BARRIER, "Discard changes", NamedTextColor.RED), c -> {
                KitDefinition k = config.kits().get(kit.id());
                if (k != null) menus.open(viewer, new PriceMenu(k, back));
            });
        }
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
