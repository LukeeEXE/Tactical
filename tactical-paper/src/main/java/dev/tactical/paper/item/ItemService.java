package dev.tactical.paper.item;

import dev.tactical.engine.match.Participant;
import dev.tactical.engine.state.MatchState;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import dev.tactical.paper.match.MatchService;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.PotionContents;
import io.papermc.paper.datacomponent.item.UseCooldown;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Custom items from {@code items/*.yml}: creates them (identified by {@code tactical:item_id} in their persistent
 * data) and runs their behaviour. Shots:
 * <ul>
 *   <li>right-click: the effects are applied to yourself;</li>
 *   <li>left-click (punch) a player: a positive shot on a teammate / a negative shot on an opponent applies the
 *       effects to them and deals no damage; any other punch is just a normal punch;</li>
 *   <li>one shot is used up per application; every shot shares one cooldown (default 1 s);</li>
 *   <li>the target gets a ring of particles in the shot's colour (no trail).</li>
 * </ul>
 * Only during a live round, by and on alive participants of the same match.
 */
public final class ItemService implements Service, Listener {

    public static final Key SHOT_COOLDOWN_GROUP = Key.key("tactical", "shot");

    /** Detonatable potions have their own cooldown group (their 30 s wait between detonations blocks only them). */
    public static Key detonateGroup(ItemDefinition d) {
        return Key.key("tactical", "detonate_" + d.id());
    }

    static boolean detonatable(ItemDefinition d) {
        return d.throwable() != null && d.throwable().stationary() != null && d.throwable().stationary().detonatable();
    }
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private final Plugin plugin;
    private final ConfigService config;
    private final MatchService matches;
    private final NamespacedKey idKey;

    public ItemService(Plugin plugin, ConfigService config, MatchService matches) {
        this.plugin = plugin;
        this.config = config;
        this.matches = matches;
        this.idKey = new NamespacedKey(plugin, "item_id");
    }

    @Override
    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        customEffects = new CustomEffects(plugin);
        Bukkit.getPluginManager().registerEvents(customEffects, plugin);
        timedEffects = new TimedEffects(plugin, matches);
        Bukkit.getPluginManager().registerEvents(timedEffects, plugin);
        throwables = new ThrowableService(plugin, matches, this);
        Bukkit.getPluginManager().registerEvents(throwables, plugin);
        doubles = new Doubles(plugin, matches);
        wallPreview = new WallPreview(plugin, this);
        Bukkit.getPluginManager().registerEvents(doubles, plugin);
        weapons = new WeaponService(plugin, this);
        Bukkit.getPluginManager().registerEvents(weapons, plugin);
        for (ItemDefinition d : config.items().values()) { // self-check: every item can be made on this server
            try {
                create(d, 1);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(java.util.logging.Level.WARNING, "[items] cannot create item '" + d.id() + "'", ex);
            }
        }
        throwables.start();
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
        if (weapons != null) HandlerList.unregisterAll(weapons);
        if (throwables != null) {
            if (doubles != null) doubles.shutdown();
            if (wallPreview != null) wallPreview.shutdown();
            HandlerList.unregisterAll(throwables);
            throwables.stop();
        }
        if (timedEffects != null) {
            HandlerList.unregisterAll(timedEffects);
            timedEffects.shutdown();
        }
        if (customEffects != null) {
            HandlerList.unregisterAll(customEffects);
            customEffects.shutdown();
        }
    }

    /** Flash, cleanse and the mining fatigue change (see {@link CustomEffects}). */
    private CustomEffects customEffects;
    private TimedEffects timedEffects;
    /** Timed throwable potions (see {@link ThrowableService}). */
    private ThrowableService throwables;
    private WeaponService weapons;
    private Doubles doubles;
    private WallPreview wallPreview;

    /** {@code /game item list} and {@code /game item give <id> [amount]} (permission tactical.admin.items). */
    public void attach(com.mojang.brigadier.builder.LiteralArgumentBuilder<io.papermc.paper.command.brigadier.CommandSourceStack> root) {
        var cmd = io.papermc.paper.command.brigadier.Commands.literal("item")
                .requires(s -> s.getSender().hasPermission("tactical.admin.items"));
        cmd.then(io.papermc.paper.command.brigadier.Commands.literal("list").executes(ctx -> {
            var sender = ctx.getSource().getSender();
            if (config.items().isEmpty()) sender.sendMessage(Component.text("No custom items (items/*.yml).", net.kyori.adventure.text.format.NamedTextColor.RED));
            for (ItemDefinition d : config.items().values()) {
                sender.sendMessage(Component.text(d.id() + " (" + d.type() + ", " + d.polarity().name().toLowerCase(Locale.ROOT)
                        + ", " + d.effects().size() + " effect(s))", net.kyori.adventure.text.format.NamedTextColor.YELLOW));
            }
            return 1;
        }));
        var id = io.papermc.paper.command.brigadier.Commands.argument("id", com.mojang.brigadier.arguments.StringArgumentType.word())
                .suggests((c, b) -> {
                    config.items().keySet().forEach(b::suggest);
                    return b.buildFuture();
                });
        com.mojang.brigadier.Command<io.papermc.paper.command.brigadier.CommandSourceStack> give = ctx -> {
            if (!(ctx.getSource().getExecutor() instanceof Player p)) {
                ctx.getSource().getSender().sendMessage(Component.text("Only players can do this.", net.kyori.adventure.text.format.NamedTextColor.RED));
                return 0;
            }
            String itemId = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "id");
            int amount = 1;
            try {
                amount = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "amount");
            } catch (IllegalArgumentException ignored) {
                // no amount given
            }
            Optional<ItemStack> item = create(itemId, amount);
            if (item.isEmpty()) {
                p.sendMessage(Component.text("Unknown item '" + itemId + "'. /game item list", net.kyori.adventure.text.format.NamedTextColor.RED));
                return 0;
            }
            p.getInventory().addItem(item.get());
            p.sendMessage(Component.text("Given " + amount + "x " + itemId + ".", net.kyori.adventure.text.format.NamedTextColor.GREEN));
            return 1;
        };
        cmd.then(io.papermc.paper.command.brigadier.Commands.literal("give").then(id.executes(give)
                .then(io.papermc.paper.command.brigadier.Commands.argument("amount",
                        com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 64)).executes(give))));
        root.then(cmd);
    }

    // ------------------------------------------------------------------ base kits

    /**
     * Clears nothing; gives the player's kit base kit (nothing before a kit is picked).
     * Custom items come from items/*.yml; vanilla items are prepared (unbreakable, lore). Armor slots are worn.
     */
    public void equipBaseKit(Player p, String kitId) {
        dev.tactical.paper.config.KitDefinition kit = kitId == null ? null : config.kits().get(kitId);
        org.bukkit.inventory.PlayerInventory inv = p.getInventory();
        teamArmour(p, inv);
        if (kit == null || kit.baseKit().isEmpty()) return; // no kit yet (kit selection) or a kit without items
        for (dev.tactical.paper.config.KitDefinition.KitItem ki : kit.baseKit()) {
            ItemStack item = stack(ki);
            if (item == null) continue;
            switch (ki.slot()) {
                case "helmet" -> inv.setHelmet(item);
                case "chestplate" -> inv.setChestplate(item);
                case "leggings" -> inv.setLeggings(item);
                case "boots" -> inv.setBoots(item);
                case "offhand" -> inv.setItemInOffHand(item);
                case "auto" -> {
                    EquipmentSlot armor = item.getType().getEquipmentSlot();
                    if (armor.isArmor() && (inv.getItem(armor) == null || inv.getItem(armor).getType().isAir())) inv.setItem(armor, item);
                    else inv.addItem(item);
                }
                default -> inv.setItem(Integer.parseInt(ki.slot()), item);
            }
        }
    }

    /** Everyone wears leather leggings and boots in their team's colour (unless the kit puts armour there). */
    private void teamArmour(Player p, org.bukkit.inventory.PlayerInventory inv) {
        var team = matches.matchOf(p.getUniqueId()).flatMap(m -> m.member(p.getUniqueId())).map(MatchMember::team).orElse(null);
        if (team == null) return;
        Color color = Color.fromRGB(dev.tactical.paper.hud.TeamStyle.color(team).value());
        for (org.bukkit.Material m : new org.bukkit.Material[]{org.bukkit.Material.LEATHER_LEGGINGS, org.bukkit.Material.LEATHER_BOOTS}) {
            EquipmentSlot slot = m.getEquipmentSlot();
            ItemStack current = inv.getItem(slot);
            if (current != null && !current.getType().isAir()) continue;
            ItemStack piece = new ItemStack(m);
            piece.setData(DataComponentTypes.DYED_COLOR, io.papermc.paper.datacomponent.item.DyedItemColor.dyedItemColor(color));
            inv.setItem(slot, dev.tactical.paper.shop.MatchShop.prepare(piece));
        }
    }

    /** Fresh stacks of a kit's base kit items in hotbar / inventory slots (slot -> item), e.g. its starting weapons. */
    public java.util.Map<Integer, ItemStack> baseItems(String kitId) {
        dev.tactical.paper.config.KitDefinition kit = kitId == null ? null : config.kits().get(kitId);
        java.util.Map<Integer, ItemStack> out = new java.util.LinkedHashMap<>();
        if (kit == null) return out;
        int auto = 100; // "auto" items: no fixed slot
        for (var ki : kit.baseKit()) {
            ItemStack item = stack(ki);
            if (item == null) continue;
            if (ki.slot().matches("\\d+")) out.put(Integer.parseInt(ki.slot()), item);
            else if (ki.slot().equals("auto")) out.put(auto++, item);
        }
        return out;
    }

    /** How many of an inventory item key ({@code tactical:<id>} or a material key) a kit's base kit gives. */
    public int baseCount(String kitId, String key) {
        dev.tactical.paper.config.KitDefinition kit = kitId == null ? null : config.kits().get(kitId);
        int n = 0;
        if (kit == null) return 0;
        for (var ki : kit.baseKit()) {
            String k = ki.item() != null ? "tactical:" + ki.item() : ki.material();
            if (k.equals(key)) n += ki.amount();
        }
        return n;
    }

    private ItemStack stack(dev.tactical.paper.config.KitDefinition.KitItem ki) {
        if (ki.item() != null) return create(ki.item(), ki.amount()).orElse(null);
        org.bukkit.Material m = org.bukkit.Material.matchMaterial(ki.material());
        if (m == null) return null;
        ItemStack item = new ItemStack(m, ki.amount());
        for (var en : ki.enchantments().entrySet()) { // e.g. the pickaxe's Efficiency II
            org.bukkit.enchantments.Enchantment ench = io.papermc.paper.registry.RegistryAccess.registryAccess()
                    .getRegistry(io.papermc.paper.registry.RegistryKey.ENCHANTMENT)
                    .get(net.kyori.adventure.key.Key.key(en.getKey()));
            if (ench != null) item.addUnsafeEnchantment(ench, en.getValue());
        }
        return dev.tactical.paper.shop.MatchShop.prepare(item);
    }

    /** Old ids (before the rename after the textures) still work, e.g. on items already in inventories or kits. */
    public Optional<ItemDefinition> definition(String id) {
        ItemDefinition d = config.items().get(id);
        if (d == null && id != null) d = config.items().get(ItemDefinition.renamedId(id));
        return Optional.ofNullable(d);
    }

    /** The custom item id of a stack, if it is one of ours. */
    public Optional<String> idOf(ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return Optional.empty();
        return Optional.ofNullable(item.getItemMeta().getPersistentDataContainer().get(idKey, PersistentDataType.STRING));
    }

    public Optional<ItemDefinition> definitionOf(ItemStack item) {
        return idOf(item).flatMap(this::definition);
    }

    /** A fresh stack of a custom item, or empty if the id is unknown. */
    public Optional<ItemStack> create(String id, int amount) {
        return definition(id).map(d -> create(d, amount));
    }

    public ItemStack create(ItemDefinition d, int amount) {
        if (d.isWeapon()) return createWeapon(d);
        ItemStack item = new ItemStack(d.material(), Math.max(1, amount));
        item.editMeta(meta -> {
            meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, d.id());
            meta.displayName(MM.deserialize(d.name()).decoration(TextDecoration.ITALIC, false));
        });
        if (!d.type().equals("potion")) item.unsetData(DataComponentTypes.CONSUMABLE); // a potion-looking shot must not be drunk
        item.setData(DataComponentTypes.MAX_STACK_SIZE, 16);
        item.setData(DataComponentTypes.USE_COOLDOWN, UseCooldown.useCooldown(Math.max(0.05f, d.cooldownTicks() / 20f))
                .cooldownGroup(detonatable(d) ? detonateGroup(d) : SHOT_COOLDOWN_GROUP).build());
        if (d.material() == org.bukkit.Material.POTION || d.material() == org.bukkit.Material.SPLASH_POTION
                || d.material() == org.bukkit.Material.LINGERING_POTION) {
            PotionContents.Builder pc = PotionContents.potionContents().customColor(Color.fromRGB(d.color().value()));
            if (vanillaThrown(d)) { // a vanilla splash / lingering potion: the game applies these effects itself
                for (ItemEffect fx : d.effects()) {
                    if (fx instanceof PotionItemEffect pe) {
                        pc.addCustomEffect(new org.bukkit.potion.PotionEffect(pe.effect(), Math.max(1, pe.durationTicks()), Math.max(0, pe.level() - 1)));
                    }
                }
            }
            item.setData(DataComponentTypes.POTION_CONTENTS, pc.build());
        }
        if (d.model() != null) item.setData(DataComponentTypes.ITEM_MODEL, net.kyori.adventure.key.Key.key(d.model()));
        item.lore(ItemLore.lines(d.category(), description(d), d.throwable() != null
                ? (d.throwable().stationary() != null && d.throwable().stationary().detonatable()
                        ? List.of(ItemLore.Usage.RIGHT_CLICK_PLACE, ItemLore.Usage.RIGHT_CLICK_DETONATE)
                : d.throwable().stationary() != null ? List.of(ItemLore.Usage.RIGHT_CLICK_PLACE)
                : !d.throwable().primable() ? List.of(ItemLore.Usage.RIGHT_CLICK_THROW)
                        : List.of(ItemLore.Usage.RIGHT_CLICK_THROW, ItemLore.Usage.LEFT_CLICK_PRIME))
                : vanillaThrown(d) ? List.of(ItemLore.Usage.RIGHT_CLICK_THROW)
                : d.type().equals("potion") ? List.of(ItemLore.Usage.RIGHT_CLICK_DRINK)
                : List.of(ItemLore.Usage.RIGHT_CLICK_USE, ItemLore.Usage.LEFT_CLICK_APPLY)));
        ItemLore.hideVanillaLines(item);
        dev.tactical.paper.arena.Placeables.decorate(item); // adventure mode: may break player blocks
        return item;
    }

    /** Description lines: MiniMessage in the description colour, with {@code <duration>} and {@code <level>}. */
    private static List<Component> description(ItemDefinition d) {
        ItemEffect first = d.effects().get(0);
        TagResolver placeholders = TagResolver.resolver(
                Placeholder.unparsed("duration", seconds(d.durationTicks())),
                Placeholder.unparsed("level", String.valueOf(first.level())));
        // helpful items in light green, harmful ones in light red; "<white>3 hearts</white>" becomes "3" + a heart
        // (dark red on harmful items); times and other values stay white
        boolean negative = d.polarity() == ItemEffect.Polarity.NEGATIVE;
        TagResolver all = TagResolver.resolver(placeholders, TagResolver.resolver("heart",
                (args, ctx) -> net.kyori.adventure.text.minimessage.tag.Tag.selfClosingInserting(
                        dev.tactical.paper.hud.ChatStyle.icon(dev.tactical.engine.pack.HudGlyphs.LORE_HEART)
                                .color(negative ? LoreIcons.DAMAGE : net.kyori.adventure.text.format.NamedTextColor.WHITE))));
        String amountColor = negative ? "<#962424>" : "<white>";
        return d.description().stream()
                .map(line -> line.replaceAll("<white>(\\d+(?:\\.\\d+)?) hearts?</white>", amountColor + "$1<heart>" + amountColor.replace("<", "</")))
                .map(line -> MM.deserialize(line, all).colorIfAbsent(negative ? ItemLore.NEGATIVE : ItemLore.DESCRIPTION))
                .toList();
    }

    static String seconds(int ticks) {
        double s = ticks / 20.0;
        return (s == Math.floor(s) ? String.valueOf((long) s) : String.format(Locale.ROOT, "%.1f", s)) + "s";
    }

    /**
     * Whether a right-click must use the main-hand item and never fall through to the offhand: anything but an empty
     * hand or a weapon (sword + offhand potion still throws the potion).
     */
    public static boolean mainHandHasPriority(ItemStack main) {
        return main != null && !main.getType().isAir() && ItemCategory.of(main.getType()) != ItemCategory.WEAPON;
    }

    /** {@code type: potion} on a splash / lingering potion: thrown and applied by the game itself. */
    static boolean vanillaThrown(ItemDefinition d) {
        return d.type().equals("potion") && (d.material() == org.bukkit.Material.SPLASH_POTION
                || d.material() == org.bukkit.Material.LINGERING_POTION);
    }

    // ------------------------------------------------------------------ drinkable potions

    /** Drinkable potions only work once the round is live (not in the buy phase or before). */
    @EventHandler(priority = EventPriority.HIGH)
    public void onStartDrinking(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (dev.tactical.paper.arena.Defusing.is(e.getPlayer().getUniqueId())) return; // denied in ArenaService
        ItemDefinition d = definitionOf(e.getItem()).orElse(null);
        if (d == null || !d.type().equals("potion")) return;
        if ((vanillaThrown(d) ? liveMatchOf(e.getPlayer()) : countdownOrLiveMatchOf(e.getPlayer())).isPresent()) return;
        e.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        dev.tactical.paper.hud.ActionBars.status(e.getPlayer(), Component.text(vanillaThrown(d)
                        ? "You can throw it once the round starts" : "You can drink it once the countdown starts",
                net.kyori.adventure.text.format.NamedTextColor.RED), 30);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDrinkTooEarly(org.bukkit.event.player.PlayerItemConsumeEvent e) {
        ItemDefinition d = definitionOf(e.getItem()).orElse(null);
        if (d != null && d.type().equals("potion") && countdownOrLiveMatchOf(e.getPlayer()).isEmpty()) e.setCancelled(true);
    }

    /** A {@code type: potion} item was drunk: its effects (with sound and colour), and no empty bottle left over. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrink(org.bukkit.event.player.PlayerItemConsumeEvent e) {
        ItemDefinition d = definitionOf(e.getItem()).orElse(null);
        if (d == null || !d.type().equals("potion")) return;
        Player p = e.getPlayer();
        CustomEffects.withItemColor(Color.fromRGB(d.color().value()), () -> {
            for (ItemEffect effect : d.effects()) effect.apply(p, p);
        });
        e.setReplacement(ItemStack.empty());
    }

    // ------------------------------------------------------------------ shots

    @EventHandler(priority = EventPriority.HIGH)
    public void onUse(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (dev.tactical.paper.arena.Defusing.is(e.getPlayer().getUniqueId())) return; // no items while defusing
        // the offhand is used when the main hand does not hold a custom item of its own
        if (e.getHand() == EquipmentSlot.OFF_HAND && mainHandHasPriority(e.getPlayer().getInventory().getItemInMainHand())) return;
        ItemStack item = e.getItem();
        ItemDefinition d = definitionOf(item).orElse(null);
        if (d == null || !d.type().equals("shot")) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        if (TimedEffects.denyConstrained(p)) return;
        GameMatch m = liveMatchOf(p).orElse(null);
        if (m == null || p.hasCooldown(item)) return;
        use(p, p, d, item);
    }

    /** Left-click: runs after friendly-fire cancellation, so it also sees (cancelled) hits on teammates. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPunch(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player source) || !(e.getEntity() instanceof Player target)) return;
        ItemStack item = source.getInventory().getItemInMainHand();
        if (item.getType().isAir()) item = source.getInventory().getItemInOffHand(); // empty main hand: the offhand shot
        ItemDefinition d = definitionOf(item).orElse(null);
        if (d == null || !d.type().equals("shot")) return;
        GameMatch m = liveMatchOf(source).orElse(null);
        if (m == null || !alive(m, target) || source.hasCooldown(item)) return;
        boolean sameTeam = m.member(source.getUniqueId()).map(MatchMember::team).orElse(null)
                == m.member(target.getUniqueId()).map(MatchMember::team).orElse(null);
        boolean valid = d.polarity() == ItemEffect.Polarity.POSITIVE ? sameTeam : !sameTeam;
        if (!valid) return; // just a regular punch (or a blocked hit on a teammate)
        e.setCancelled(true);
        use(source, target, d, item);
    }

    private void use(Player source, Player target, ItemDefinition d, ItemStack item) {
        CustomEffects.withItemColor(Color.fromRGB(d.color().value()), () -> {
            for (ItemEffect effect : d.effects()) {
                if (effect instanceof FlashItemEffect f) flashAround(source, f);
                else effect.apply(target, source);
            }
        });
        item.setAmount(item.getAmount() - 1);
        if (d.cooldownTicks() > 0) source.setCooldown(SHOT_COOLDOWN_GROUP, d.cooldownTicks());
        target.getWorld().playSound(target.getLocation(), "tactical:shot.use", org.bukkit.SoundCategory.PLAYERS, 1f, 1f);
        Particle.DustOptions dust = new Particle.DustOptions(Color.fromRGB(d.color().value()), 1.0f);
        ring(target, dust, d.ringRadius());
        // Only the ring: no trail while the effect lasts.
    }

    /**
     * A flashing shot: everyone in the match looking at the player who used it is flashed for the full time (16 blocks,
     * nothing in between), the user too but one second shorter.
     */
    private void flashAround(Player source, FlashItemEffect f) {
        GameMatch m = matches.matchOf(source.getUniqueId()).orElse(null);
        f.applyFor(source, Math.max(10, f.durationTicks() - 20));
        if (m == null) return;
        org.bukkit.Location body = source.getLocation().add(0, 1.0, 0);
        for (Player t : m.onlinePlayers()) {
            if (t.equals(source) || !t.getWorld().equals(source.getWorld()) || !alive(m, t)) continue;
            if (ThrowableService.looksAt(t, body, 16)) f.applyFor(t, f.durationTicks());
        }
    }

    /** A weapon: the vanilla item with its own model, name, stats, blocking and lore; unbreakable. */
    private ItemStack createWeapon(ItemDefinition d) {
        ItemDefinition.Weapon w = d.weapon();
        ItemStack item = new ItemStack(d.material());
        item.editMeta(meta -> {
            meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, d.id());
            meta.displayName(MM.deserialize(d.name()).decoration(TextDecoration.ITALIC, false));
        });
        if (d.model() != null) item.setData(DataComponentTypes.ITEM_MODEL, net.kyori.adventure.key.Key.key(d.model()));
        item.setData(DataComponentTypes.UNBREAKABLE);
        for (java.util.Map.Entry<String, Integer> en : w.enchantments().entrySet()) { // e.g. Punch Bow, Knockback I sword
            org.bukkit.enchantments.Enchantment ench = org.bukkit.Registry.ENCHANTMENT.get(org.bukkit.NamespacedKey.minecraft(en.getKey()));
            if (ench != null) item.addUnsafeEnchantment(ench, en.getValue());
        }
        if (w.attackDamage() > 0 || w.attackSpeed() > 0) {
            var mods = io.papermc.paper.datacomponent.item.ItemAttributeModifiers.itemAttributes();
            // totals as shown in the tooltip: the player's base is 1 damage and 4 attacks a second
            if (w.attackDamage() > 0) mods.addModifier(org.bukkit.attribute.Attribute.ATTACK_DAMAGE,
                    new org.bukkit.attribute.AttributeModifier(new org.bukkit.NamespacedKey(plugin, "weapon_damage"),
                            w.attackDamage() - 1, org.bukkit.attribute.AttributeModifier.Operation.ADD_NUMBER,
                            org.bukkit.inventory.EquipmentSlotGroup.MAINHAND));
            if (w.attackSpeed() > 0) mods.addModifier(org.bukkit.attribute.Attribute.ATTACK_SPEED,
                    new org.bukkit.attribute.AttributeModifier(new org.bukkit.NamespacedKey(plugin, "weapon_speed"),
                            w.attackSpeed() - 4, org.bukkit.attribute.AttributeModifier.Operation.ADD_NUMBER,
                            org.bukkit.inventory.EquipmentSlotGroup.MAINHAND));
            item.setData(DataComponentTypes.ATTRIBUTE_MODIFIERS, mods.build());
        }
        if (w.block() != null) {
            // right-click raises it like a 1.8 sword; the damage / knockback reduction is applied by WeaponService
            item.setData(DataComponentTypes.BLOCKS_ATTACKS, io.papermc.paper.datacomponent.item.BlocksAttacks.blocksAttacks()
                    .blockDelaySeconds(0f).disableCooldownScale(0f).build());
        }
        List<net.kyori.adventure.text.Component> desc = new java.util.ArrayList<>();
        for (String line : d.description()) {
            if (line.toLowerCase(java.util.Locale.ROOT).contains("offhand")) continue; // shown as its own usage line
            desc.add(MM.deserialize(line).colorIfAbsent(ItemLore.NEGATIVE));
        }
        double melee = w.attackDamage() > 0 ? w.attackDamage() : LoreIcons.meleeDamage(d.material());
        LoreIcons.WeaponLore wl = LoreIcons.weapon(d.material(), melee, w.arrowBonus(), w.attackSpeed(), w.offhand(),
                w.critical(), w.fullChargeTicks(), w.fullChargeDamage());
        List<net.kyori.adventure.text.Component> allDesc = new java.util.ArrayList<>(wl.description());
        allDesc.addAll(desc); // the weapon's own lines after its damage
        item.lore(ItemLore.lines(ItemCategory.WEAPON, allDesc, List.of(), wl.usage()));
        ItemLore.hideVanillaLines(item);
        dev.tactical.paper.arena.Placeables.decorate(item);
        return item;
    }

    /** A ring of particles around the player, at waist height. */
    private static void ring(Player target, Particle.DustOptions dust, double radius) {
        Location c = target.getLocation().add(0, 1.0, 0);
        int points = (int) Math.max(16, Math.round(radius * 24));
        for (int i = 0; i < points; i++) {
            double a = 2 * Math.PI * i / points;
            target.getWorld().spawnParticle(Particle.DUST, c.getX() + Math.cos(a) * radius, c.getY(), c.getZ() + Math.sin(a) * radius,
                    1, 0, 0, 0, 0, dust, true);
        }
    }

    /** A few particles around the player every 4 ticks while the effect lasts (stops early when they leave or die). */
    private void trail(Player target, Particle.DustOptions dust, int ticks) {
        BukkitTask[] task = new BukkitTask[1];
        int[] left = {ticks};
        task[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            left[0] -= 4;
            GameMatch m = matches.matchOf(target.getUniqueId()).orElse(null);
            if (left[0] <= 0 || !target.isOnline() || m == null || !alive(m, target)) {
                task[0].cancel();
                return;
            }
            ThreadLocalRandom r = ThreadLocalRandom.current();
            for (int i = 0; i < 2; i++) {
                double a = r.nextDouble(2 * Math.PI);
                Location l = target.getLocation().add(Math.cos(a) * 0.45, r.nextDouble(0.1, 1.8), Math.sin(a) * 0.45);
                target.getWorld().spawnParticle(Particle.DUST, l, 1, 0, 0, 0, 0, dust);
            }
        }, 4L, 4L);
    }

    /** The player's match if a round is being played and they are alive in it. */
    private Optional<GameMatch> liveMatchOf(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m == null || m.flow().isPaused()) return Optional.empty();
        if (m.state() != MatchState.ROUND_LIVE && m.state() != MatchState.BOMB_PLANTED) return Optional.empty();
        return alive(m, p) ? Optional.of(m) : Optional.empty();
    }

    /** Like {@link #liveMatchOf}, but also during the 5 s countdown before the round (potions may be drunk then). */
    private Optional<GameMatch> countdownOrLiveMatchOf(Player p) {
        GameMatch m = matches.matchOf(p.getUniqueId()).orElse(null);
        if (m != null && !m.flow().isPaused() && m.state() == MatchState.ROUND_STARTING && alive(m, p)) return Optional.of(m);
        return liveMatchOf(p);
    }

    private static boolean alive(GameMatch m, Player p) {
        return m.isMember(p.getUniqueId()) && m.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false);
    }
}
