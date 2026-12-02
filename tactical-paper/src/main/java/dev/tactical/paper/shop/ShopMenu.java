package dev.tactical.paper.shop;

import dev.tactical.engine.mode.ModeRules;
import dev.tactical.paper.gui.Icons;
import dev.tactical.paper.gui.Menu;
import dev.tactical.paper.gui.MenuView;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.CustomModelData;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * Buy-phase shop of the player's CURRENT KIT: melee (row 1), utility (row 3) and ranged (row 5) on a custom
 * background; money (gold ingot) and exit (door) in row 0. Left-click buys, right-click sells back (weapons: or requests it from the team) something bought
 * this round. Entry icons are the real items with their lore plus price lines.
 */
final class ShopMenu extends Menu {

    private final MatchShop shop;
    private final Icons icons;

    private final MatchShop.ItemFactory factory;

    private final dev.tactical.paper.gui.MenuService menus;

    ShopMenu(MatchShop shop, Icons icons, MatchShop.ItemFactory factory, dev.tactical.paper.gui.MenuService menus) {
        this.menus = menus;
        this.factory = factory;
        this.shop = shop;
        this.icons = icons;
    }

    MatchShop shop() {
        return shop;
    }

    // Slot layout (6-row chest), matching the background textures (see PackBuilder.generateGui).
    /** Player-inventory slots under the confirm button (row 3, columns 3-5; the button is drawn from the middle one). */
    static final int CONFIRM_LEFT = 30, CONFIRM_SLOT = 31, CONFIRM_RIGHT = 32;
    static final int[] MELEE_SLOTS = {10, 11, 12, 13, 14};      // row 1, columns 1-5
    static final int[] UTILITY_SLOTS = {29, 30, 31};            // row 3, columns 2-4
    static final int[] RANGED_SLOTS = {46, 47, 48, 49, 50};     // row 5, columns 1-5
    static final int[] ABSORPTION_SLOTS = {16, 25, 34};         // column 7, rows 1-3 (top = fewest hearts)
    static final int[] ARROW_SLOTS = {52};                      // row 5, column 7
    /** Slot of the money item (row 0, column 8: item x 152). It draws "$1,234" up into the header's right box, right-aligned. */
    static final int MONEY_SLOT = 8;
    private static final int MONEY_SLOT_X = 152, MONEY_RIGHT = 167; // text ends (incl. Pinch's trailing 1 px) at x 167, box interior 138..169
    private static final net.kyori.adventure.text.format.TextColor HEADER_TEXT = net.kyori.adventure.text.format.TextColor.color(0xE4E8FA);

    /**
     * The whole screen is drawn by the title: header (with the shop icon and "SHOP" in Pinch), the slot panel and the
     * cover over the player inventory, each a glyph of the {@code tactical:gui_shop} font placed with spaces. The
     * title starts at x 8 of the screen; glyphs are white so the default (grey) title colour does not tint them.
     */
    @Override
    public Component title(Player viewer) {
        net.kyori.adventure.key.Key font = net.kyori.adventure.key.Key.key("tactical", "gui_shop");
        java.util.function.Function<Character, Component> glyph = c -> Component.text(String.valueOf(c)).font(font);
        return Component.text()
                .append(dev.tactical.paper.hud.TextOffsets.space(-8))                                 // x 0
                .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_SHOP_HEADER))            // 176 + 1
                .append(dev.tactical.paper.hud.TextOffsets.space(-177 + 6))                           // x 6
                .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_SHOP_BODY))              // 164 + 1
                .append(dev.tactical.paper.hud.TextOffsets.space(-165 - 6))                           // x 0
                .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_SHOP_FOOTER))            // 176 + 1
                .append(dev.tactical.paper.hud.TextOffsets.space(-177 + 7))                           // x 7: icon box
                .append(glyph.apply(dev.tactical.engine.pack.PackBuilder.GUI_SHOP_ICON))              // 16 + 1
                .append(dev.tactical.paper.hud.TextOffsets.space(37 - 7 - 17))                        // x 37: 3 px into the bar
                .append(Component.text("SHOP", HEADER_TEXT).font(net.kyori.adventure.key.Key.key("tactical", "pinch_up_14")))
                .build()
                .color(NamedTextColor.WHITE)
                .shadowColor(net.kyori.adventure.text.format.ShadowColor.none());
    }

    @Override
    public void render(Player viewer, MenuView view) {
        int money = shop.economy().balance(viewer.getUniqueId());
        view.set(MONEY_SLOT, moneyItem(money));
        ShopDefinition def = shop.shopOf(viewer.getUniqueId());
        place(viewer, view, def.entries(ShopDefinition.Category.MELEE), MELEE_SLOTS, money);
        place(viewer, view, def.entries(ShopDefinition.Category.UTILITY), UTILITY_SLOTS, money);
        place(viewer, view, def.entries(ShopDefinition.Category.RANGED), RANGED_SLOTS, money);
        place(viewer, view, def.entries(ShopDefinition.Category.ABSORPTION), ABSORPTION_SLOTS, money);
        place(viewer, view, def.entries(ShopDefinition.Category.ARROWS), ARROW_SLOTS, money);
    }

    /** Entries centred in their row's slots (3 entries in a 5-slot row use the middle three). */
    private void place(Player viewer, MenuView view, List<ShopEntry> entries, int[] slots, int money) {
        int n = Math.min(entries.size(), slots.length);
        int start = (slots.length - n) / 2;
        for (int i = 0; i < n; i++) {
            ShopEntry e = entries.get(i);
            view.set(slots[start + i], entryIcon(viewer, e, money), click -> {
                // melee / ranged: right-click sells back what you bought this round, otherwise requests it from your team
                // (or cancels your open request); owned (or gifted) items cannot be requested
                if ((click == ClickType.RIGHT || click == ClickType.SHIFT_RIGHT) && requestable(e)
                        && !shop.canSellBack(viewer.getUniqueId(), e.id())) {
                    if (shop.owns(viewer.getUniqueId(), e.id()) && !shop.requested(viewer.getUniqueId(), e.id())) {
                        deny(viewer, shop.canSellBack(viewer.getUniqueId(), e.id()) ? "" : "You already have this; only items you bought this round can be sold back");
                    } else {
                        request(viewer, e);
                    }
                    return;
                }
                if (click == ClickType.RIGHT || click == ClickType.SHIFT_RIGHT) {
                    if (shop.sellBack(viewer, e.id())) {
                        viewer.playSound(viewer.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1f, 0.7f);
                    } else {
                        deny(viewer, "Only items bought this round can be sold back");
                    }
                    return;
                }
                ItemStack[] hotbarBefore = new ItemStack[9];
                for (int h = 0; h < 9; h++) {
                    ItemStack it = viewer.getInventory().getItem(h);
                    hotbarBefore[h] = it == null ? null : it.clone();
                }
                MatchShop.BuyResult r = shop.buy(viewer, e.id());
                if (r == MatchShop.BuyResult.OK && swapped) pullNewItemsIntoRow(viewer, viewer.getInventory(), hotbarBefore);
                if (r == MatchShop.BuyResult.OK) {
                    viewer.playSound(viewer.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.4f);
                } else {
                    deny(viewer, message(r));
                }
            });
        }
    }

    // ------------------------------------------------------------------ buy requests

    private static final long REQUEST_COOLDOWN_MS = 2000;
    private final java.util.Map<java.util.UUID, Long> lastRequest = new java.util.HashMap<>();

    /** Weapons (and their enchantments) can be requested: right-click asks teammates to buy it for you. */
    private static boolean requestable(ShopEntry e) {
        return e.category().equals(ShopDefinition.Category.MELEE.id) || e.category().equals(ShopDefinition.Category.RANGED.id);
    }

    /**
     * Toggles a buy request: the first right-click sends "Name requests Longbow ($650) [ACCEPT]" to the teammates
     * (hovering the item name shows its tooltip; ACCEPT buys it for the requester with the clicker's money), the next
     * one cancels it. A request stands until someone buys it, it is cancelled, or the buy phase ends.
     */
    private void request(Player viewer, ShopEntry e) {
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastRequest.getOrDefault(viewer.getUniqueId(), 0L) < REQUEST_COOLDOWN_MS) {
            deny(viewer, "Wait a moment");
            return;
        }
        lastRequest.put(viewer.getUniqueId(), nowMs);
        Component who = Component.text(viewer.getName(), shop.teamColor(viewer));
        if (shop.cancelRequest(viewer.getUniqueId(), e.id())) {
            Component line = dev.tactical.paper.hud.ChatStyle.line(dev.tactical.engine.pack.HudGlyphs.CHAT_MONEY, NamedTextColor.GRAY,
                    Component.text().append(who).append(Component.text(" cancelled the request for ", NamedTextColor.GRAY))
                            .append(itemName(e)).build());
            for (Player t : shop.teammates(viewer)) t.sendMessage(line);
            viewer.playSound(viewer, Sound.UI_BUTTON_CLICK, 0.6f, 0.9f);
            return;
        }
        if (shop.teammates(viewer).size() <= 1) {
            deny(viewer, "No teammate to ask");
            return;
        }
        shop.addRequest(viewer.getUniqueId(), e.id());
        Component body = Component.text().append(who).append(Component.text(" requests ", NamedTextColor.GRAY))
                .append(itemName(e)).append(Component.text(" ($" + String.format("%,d", e.price()) + ")", NamedTextColor.GOLD))
                .build();
        Component accept = dev.tactical.paper.hud.ChatStyle.icon(dev.tactical.engine.pack.HudGlyphs.CHAT_ACCEPT)
                // a custom click action: no "run this command?" confirmation screen (run_command clicks get one)
                .clickEvent(net.kyori.adventure.text.event.ClickEvent.custom(ShopService.BUY_REQUEST_CLICK,
                        net.kyori.adventure.nbt.api.BinaryTagHolder.binaryTagHolder("\"" + viewer.getUniqueId() + " " + e.id() + "\"")))
                .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(Component.text(
                        "Buy " + e.name() + " for " + viewer.getName() + " ($" + String.format("%,d", e.price()) + ")",
                        NamedTextColor.GREEN)));
        for (Player t : shop.teammates(viewer)) {
            if (t.equals(viewer)) {
                t.sendMessage(dev.tactical.paper.hud.ChatStyle.line(dev.tactical.engine.pack.HudGlyphs.CHAT_MONEY, NamedTextColor.GOLD,
                        Component.text().append(body).append(Component.text(" - right-click it again to cancel", NamedTextColor.DARK_GRAY)).build()));
                continue;
            }
            t.sendMessage(dev.tactical.paper.hud.ChatStyle.line(dev.tactical.engine.pack.HudGlyphs.CHAT_MONEY, NamedTextColor.GOLD,
                    Component.text().append(body).append(Component.text(" ")).append(accept).build()));
            t.playSound(t, Sound.BLOCK_NOTE_BLOCK_PLING, 0.7f, 1.6f);
        }
        viewer.playSound(viewer, Sound.UI_BUTTON_CLICK, 0.6f, 1.4f);
    }

    /** The entry's name; hovering it shows the weapon's tooltip (its real item), or a line for an enchantment. */
    private Component itemName(ShopEntry e) {
        ItemStack real = e.kind() == ShopEntry.Kind.ITEM ? factory.create(e, 1) : null;
        Component name = Component.text(e.name(), NamedTextColor.WHITE);
        return real != null ? name.hoverEvent(real.asHoverEvent())
                : name.hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(Component.text(e.name(), NamedTextColor.WHITE)
                .append(Component.newline()).append(Component.text("Upgrade for your weapon", NamedTextColor.GRAY))));
    }

    // ------------------------------------------------------------------ hotbar arranging

    /** Inventory row shown by the footer texture (player slots 9-17): it stands in for the hotbar while open. */
    static final int ROW_START = 9;
    private boolean swapped;

    /** Whatever was in the three slots under the confirm button while the shop is open. */
    private final ItemStack[] underButton = new ItemStack[3];

    /** The hotbar is moved into the visible row so it can be rearranged there; the confirm button is placed. */
    @Override
    public void onOpen(Player viewer) {
        org.bukkit.inventory.PlayerInventory inv = viewer.getInventory();
        swapRows(inv);
        for (int i = 0; i < 3; i++) underButton[i] = inv.getItem(CONFIRM_LEFT + i);
        // The button is drawn 3 slots wide from the middle slot; invisible items keep purchases out of the side slots.
        inv.setItem(CONFIRM_LEFT, blank());
        // Display only: one item whose model covers all 3 slots; it cannot be taken, a click on any of the 3 confirms.
        ItemStack button = model(dev.tactical.engine.pack.PackBuilder.MODEL_SHOP_CONFIRM);
        button.setData(io.papermc.paper.datacomponent.DataComponentTypes.TOOLTIP_DISPLAY,
                io.papermc.paper.datacomponent.item.TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
        inv.setItem(CONFIRM_SLOT, button);
        inv.setItem(CONFIRM_RIGHT, blank());
        swapped = true;
    }

    @Override
    public boolean onPlayerSlotClick(Player viewer, int slot, ClickType click) {
        if (slot < CONFIRM_LEFT || slot > CONFIRM_RIGHT) return false;
        viewer.playSound(viewer.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
        viewer.closeInventory(); // onClose applies the hotbar
        return true;
    }

    /**
     * The money as ONE item (pack model {@code tactical:money}): k-th character from the right in strings[k], its x
     * offset from this slot in floats[k], laid out with Pinch's real advances.
     */
    private static ItemStack moneyItem(int money) {
        String text = "$" + String.format("%,d", money);
        if (text.length() > dev.tactical.engine.pack.PackBuilder.MONEY_PARTS) text = text.substring(0, dev.tactical.engine.pack.PackBuilder.MONEY_PARTS);
        int[] left = new int[text.length()];
        int x = MONEY_RIGHT - dev.tactical.paper.item.ItemLore.pinchWidth(text);
        for (int i = 0; i < text.length(); i++) {
            left[i] = x;
            x += dev.tactical.paper.item.ItemLore.pinchWidth(String.valueOf(text.charAt(i)));
        }
        CustomModelData.Builder data = CustomModelData.customModelData();
        for (int k = 0; k < text.length(); k++) {
            int i = text.length() - 1 - k;
            data.addString(dev.tactical.engine.pack.PackBuilder.moneyCharName(text.charAt(i)));
            data.addFloat(left[i] - MONEY_SLOT_X);
        }
        ItemStack item = model("tactical:money");
        item.setData(DataComponentTypes.CUSTOM_MODEL_DATA, data.build());
        item.setData(DataComponentTypes.TOOLTIP_DISPLAY, io.papermc.paper.datacomponent.item.TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
        return item;
    }

    /** An item drawn with one of the pack's item models (plain paper underneath). */
    private static ItemStack model(String modelKey) {
        ItemStack item = new ItemStack(Material.PAPER);
        item.setData(io.papermc.paper.datacomponent.DataComponentTypes.ITEM_MODEL, net.kyori.adventure.key.Key.key(modelKey));
        return item;
    }

    private static ItemStack blank() {
        ItemStack item = model(dev.tactical.engine.pack.PackBuilder.MODEL_BLANK);
        item.setData(io.papermc.paper.datacomponent.DataComponentTypes.TOOLTIP_DISPLAY,
                io.papermc.paper.datacomponent.item.TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
        return item;
    }

    @Override
    public boolean editablePlayerSlot(int slot) {
        return swapped && slot >= ROW_START && slot < ROW_START + 9;
    }

    /** Closing puts the row, in its new order, back on the hotbar (and anything held on the cursor into it). */
    @Override
    public void onClose(Player viewer) {
        if (!swapped) return;
        swapped = false;
        org.bukkit.inventory.PlayerInventory inv = viewer.getInventory();
        for (int i = 0; i < 3; i++) inv.setItem(CONFIRM_LEFT + i, underButton[i]); // button and blanks go away
        ItemStack cursor = viewer.getItemOnCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            viewer.setItemOnCursor(null);
            if (!putInRow(inv, cursor)) inv.addItem(cursor).values().forEach(left -> viewer.getWorld().dropItem(viewer.getLocation(), left));
        }
        swapRows(inv);
        shop.rememberLayout(viewer);
    }

    private static void swapRows(org.bukkit.inventory.PlayerInventory inv) {
        for (int i = 0; i < 9; i++) {
            ItemStack hot = inv.getItem(i);
            inv.setItem(i, inv.getItem(ROW_START + i));
            inv.setItem(ROW_START + i, hot);
        }
    }

    /** Merges into / fills the visible row; false if it does not fit. */
    private static boolean putInRow(org.bukkit.inventory.PlayerInventory inv, ItemStack item) {
        int left = item.getAmount();
        for (int i = ROW_START; i < ROW_START + 9 && left > 0; i++) {
            ItemStack s = inv.getItem(i);
            if (s != null && s.isSimilar(item) && s.getAmount() < s.getMaxStackSize()) {
                int add = Math.min(left, s.getMaxStackSize() - s.getAmount());
                s.setAmount(s.getAmount() + add);
                left -= add;
            }
        }
        for (int i = ROW_START; i < ROW_START + 9 && left > 0; i++) {
            ItemStack s = inv.getItem(i);
            if (s == null || s.getType().isAir()) {
                ItemStack put = item.clone();
                put.setAmount(Math.min(left, item.getMaxStackSize()));
                inv.setItem(i, put);
                left -= put.getAmount();
            }
        }
        item.setAmount(left);
        return left <= 0;
    }

    /** A purchase lands where addItem puts it (often the real hotbar, hidden right now): move it into the row. */
    private void pullNewItemsIntoRow(Player viewer, org.bukkit.inventory.PlayerInventory inv, ItemStack[] hotbarBefore) {
        for (int i = 0; i < 9; i++) {
            ItemStack now = inv.getItem(i);
            if (now == null || now.getType().isAir()) continue;
            ItemStack before = hotbarBefore[i];
            int added = before == null || before.getType().isAir() ? now.getAmount()
                    : before.isSimilar(now) ? now.getAmount() - before.getAmount() : now.getAmount();
            if (added <= 0) continue;
            if (before != null && !before.getType().isAir()) continue; // merged into a stack the player keeps there (e.g. arrows): stays
            ItemStack moving = now.clone();
            moving.setAmount(added);
            // back into the slot this item used to have, if that slot is free
            int slot = shop.rememberedSlot(viewer.getUniqueId(), shop.layoutKey(viewer.getUniqueId(), moving),
                    s -> inv.getItem(ROW_START + s) == null || inv.getItem(ROW_START + s).getType().isAir());
            if (slot >= 0) {
                inv.setItem(ROW_START + slot, moving.clone());
                moving.setAmount(0);
            } else {
                putInRow(inv, moving);
            }
            int stays = now.getAmount() - (added - moving.getAmount());
            if (stays <= 0) inv.setItem(i, null);
            else now.setAmount(stays);
        }
    }

    private static ItemStack named(ItemStack item, Component name, List<Component> lore) {
        item.editMeta(meta -> {
            meta.displayName(name.decoration(TextDecoration.ITALIC, false));
            meta.lore(lore.stream().map(c -> c.decoration(TextDecoration.ITALIC, false)).toList());
        });
        return item;
    }

    private ItemStack entryIcon(Player viewer, ShopEntry e, int money) {
        // The real item (with its lore) for item entries; an enchanted book with an ENCHANT tag for upgrades.
        ItemStack real = e.kind() == ShopEntry.Kind.ITEM ? factory.create(e, 1) : null;
        ItemStack item = real != null ? real : icons.icon("shop.category", Component.empty(), List.of())
                .withType(e.kind() == ShopEntry.Kind.ENCHANT ? Material.ENCHANTED_BOOK : Material.PAPER);
        if (e.kind() == ShopEntry.Kind.ABSORPTION) {
            item.lore(List.of(dev.tactical.paper.item.ItemLore.tag(dev.tactical.paper.item.ItemCategory.ABSORPTION), Component.empty(),
                    Component.text("Gain ", dev.tactical.paper.item.ItemLore.DESCRIPTION)
                            .append(Component.text(e.level() + " absorption hearts", NamedTextColor.WHITE))
                            .append(Component.text(" for this round.", dev.tactical.paper.item.ItemLore.DESCRIPTION))));
        }
        if (e.kind() == ShopEntry.Kind.ENCHANT) {
            List<Component> l = new ArrayList<>();
            l.add(dev.tactical.paper.item.ItemLore.tag(dev.tactical.paper.item.ItemCategory.ENCHANT));
            l.add(Component.empty());
            l.addAll(enchantDescription(e.enchantment(), e.level()));
            item.lore(l);
        }
        if (e.iconModel() != null) item.setData(DataComponentTypes.ITEM_MODEL, net.kyori.adventure.key.Key.key(e.iconModel()));
        int carried = shop.carried(viewer.getUniqueId(), e.id());
        MatchShop.BuyResult can = shop.canBuy(viewer, e);
        List<Component> lore = new ArrayList<>();
        List<Component> existing = item.lore();
        if (existing != null && !existing.isEmpty()) {
            lore.addAll(existing);
        } else {
            lore.add(dev.tactical.paper.item.ItemLore.tag(e.kind() == ShopEntry.Kind.ENCHANT
                    ? dev.tactical.paper.item.ItemCategory.ENCHANT : dev.tactical.paper.item.ItemCategory.of(item.getType())));
        }
        lore.add(Component.empty());
        lore.add(Component.text("Price: $" + String.format("%,d", e.price()), e.price() <= money ? NamedTextColor.GREEN : NamedTextColor.RED));
        lore.add(Component.text("Owned: " + carried + "/" + e.maxCarry(), NamedTextColor.GRAY));
        if (can != MatchShop.BuyResult.OK) lore.add(Component.text(message(can), NamedTextColor.RED));
        if (requestable(e)) {
            boolean asked = shop.requested(viewer.getUniqueId(), e.id());
            if (asked) lore.add(Component.text("Requested from your team", NamedTextColor.GOLD));
            lore.add(Component.text("Left-click: buy   Right-click: " + (shop.canSellBack(viewer.getUniqueId(), e.id()) ? "sell back"
                    : asked ? "cancel the request" : shop.owns(viewer.getUniqueId(), e.id()) ? "-" : "request"), NamedTextColor.DARK_GRAY));
        } else {
            lore.add(Component.text("Left-click: buy   Right-click: sell back", NamedTextColor.DARK_GRAY));
        }
        item.setData(DataComponentTypes.CUSTOM_MODEL_DATA, CustomModelData.customModelData().addString("tactical:shop/" + e.id()).build());
        if (e.kind() == ShopEntry.Kind.ITEM && e.amount() > 1) item.setAmount(e.amount());
        item.editMeta(meta -> {
            meta.displayName(Component.text(e.name(), can == MatchShop.BuyResult.OK ? NamedTextColor.WHITE : NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(lore.stream().map(c -> c.decoration(TextDecoration.ITALIC, false)).toList());
        });
        return item;
    }

    /** A short description of what an enchantment upgrade does (green, amounts in white). */
    static List<Component> enchantDescription(String enchantment, int level) {
        net.kyori.adventure.text.format.TextColor d = dev.tactical.paper.item.ItemLore.DESCRIPTION;
        String id = enchantment == null ? "" : enchantment.toLowerCase(java.util.Locale.ROOT).replace("minecraft:", "");
        Component heart = dev.tactical.paper.hud.ChatStyle.icon(dev.tactical.engine.pack.HudGlyphs.LORE_HEART).color(NamedTextColor.WHITE);
        return switch (id) {
            case "sharpness" -> List.of(Component.text("Your melee weapon deals ", d)
                    .append(Component.text("+" + dev.tactical.paper.item.LoreIcons.hearts(0.5 + 0.5 * level), NamedTextColor.WHITE)).append(heart)
                    .append(Component.text(" more", d)), Component.text("damage per hit.", d));
            case "smite", "bane_of_arthropods" -> List.of(Component.text("No effect on players.", d));
            case "knockback" -> List.of(Component.text("Your melee hits knock opponents", d),
                    Component.text("back ", d).append(Component.text("~" + 3 * level + " blocks", NamedTextColor.WHITE)).append(Component.text(" further.", d)));
            case "punch" -> List.of(Component.text("Your arrows knock opponents", d),
                    Component.text("back ", d).append(Component.text("~" + 3 * level + " blocks", NamedTextColor.WHITE)).append(Component.text(" further.", d)));
            case "power" -> List.of(Component.text("Your arrows deal ", d)
                    .append(Component.text("+" + 25 * (level + 1) + "%", NamedTextColor.WHITE)).append(Component.text(" damage.", d)));
            case "quick_charge" -> List.of(Component.text("Your crossbow loads ", d)
                    .append(Component.text(String.format(java.util.Locale.ROOT, "%.2fs", Math.max(0, 1.25 - 0.25 * level)).replace(".00s", "s"), NamedTextColor.WHITE))
                    .append(Component.text(" faster.", d)));
            case "piercing" -> List.of(Component.text("Your bolts pass through ", d)
                    .append(Component.text(level + (level == 1 ? " player" : " players"), NamedTextColor.WHITE)).append(Component.text(".", d)));
            case "multishot" -> List.of(Component.text("Your crossbow fires ", d).append(Component.text("3 arrows", NamedTextColor.WHITE))
                    .append(Component.text(" at once.", d)));
            case "flame" -> List.of(Component.text("Your arrows set opponents on fire.", d));
            case "fire_aspect" -> List.of(Component.text("Your melee hits set opponents on fire.", d));
            case "efficiency" -> List.of(Component.text("Your tool breaks blocks faster.", d));
            case "protection" -> List.of(Component.text("Your armour blocks ", d)
                    .append(Component.text(4 * level + "%", NamedTextColor.WHITE)).append(Component.text(" more damage.", d)));
            default -> List.of(Component.text("Upgrades your item.", d));
        };
    }

    private static void deny(Player p, String msg) {
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.6f);
        dev.tactical.paper.hud.ActionBars.status(p, Component.text(msg, NamedTextColor.RED));
    }

    static String message(MatchShop.BuyResult r) {
        return switch (r) {
            case OK -> "";
            case NOT_BUY_PHASE -> "You can only buy during the buy phase";
            case DEAD -> "You are dead";
            case DISABLED, UNKNOWN -> "Not for sale";
            case TOO_POOR -> "Not enough money";
            case MAX_CARRY -> "You already carry the maximum";
            case NOTHING_TO_ENCHANT -> "You have no item this enchantment applies to";
            case ALREADY_ENCHANTED -> "Already enchanted";
            case INVENTORY_FULL -> "Your inventory is full";
            case ALREADY_OWNED -> "You already have this many hearts or more";
            case REQUEST_GONE -> "That request is no longer open";
            case NOT_TEAMMATE -> "You can only buy for your teammates";
        };
    }
}
