package dev.tactical.paper.shop;

import dev.tactical.engine.economy.EconomyChange;
import dev.tactical.engine.economy.MatchEconomy;
import dev.tactical.engine.match.Participant;
import dev.tactical.engine.record.EventTypes;
import dev.tactical.engine.record.RecordingSink;
import dev.tactical.engine.state.MatchState;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.ToIntFunction;

/**
 * Economy and purchases of ONE match. The purchase LEDGER is authoritative, never the items: every round the items
 * are re-created from it, so moving items around can never duplicate a purchase, and expiry/death loss are exact.
 *
 * <p>Purchased items carry no per-purchase tag so they STACK with each other and with the loadout (e.g. arrows).
 * What a player still owns is derived at round end by counting that item (custom item id, else material) in the
 * inventory and subtracting what the loadout gave (used items are consumed oldest-purchase-first).
 * <ul>
 *   <li>Unused purchases are kept from round to round (item-retention-rounds -1, the default); with a retention of
 *   R, bought in round N: usable in rounds N..N+R while unused, dropped at the start of the round after.</li>
 *   <li>Dying loses every purchase, including enchantments (the enchanted item is gone, so it can be bought again).</li>
 *   <li>Halftime clears purchases if configured.</li>
 * </ul>
 */
public final class MatchShop {

    /** One purchase. {@code amount} is what the player still has of it (reconciled at round end). */
    /**
     * {@code giver}: the teammate who bought it for this player (from a buy request), null if bought by the player.
     * A gift is never sold back; upgrading it (buying another weapon of that kind) refunds the giver.
     */
    public record Purchase(String entryId, int round, int amount, UUID giver) {
        public Purchase(String entryId, int round, int amount) {
            this(entryId, round, amount, null);
        }

        public boolean gifted() {
            return giver != null;
        }
    }

    public enum BuyResult { OK, NOT_BUY_PHASE, DEAD, DISABLED, UNKNOWN, TOO_POOR, MAX_CARRY, NOTHING_TO_ENCHANT, ALREADY_ENCHANTED, INVENTORY_FULL, ALREADY_OWNED, REQUEST_GONE, NOT_TEAMMATE }

    private final GameMatch match;
    private final MatchEconomy economy;
    /** Each player's shop is their current kit's shop. */
    private final java.util.function.Function<UUID, ShopDefinition> shopOf;
    private final java.util.function.ToIntBiFunction<UUID, String> baseCount;
    /** A player's base kit items by slot (fresh stacks): the starting weapon comes back when a bought one is sold. */
    private java.util.function.Function<UUID, Map<Integer, ItemStack>> baseItems = id -> Map.of();

    void setBaseItems(java.util.function.Function<UUID, Map<Integer, ItemStack>> f) {
        baseItems = f;
    }
    private final ItemFactory factory;
    private final Map<UUID, List<Purchase>> ledger = new HashMap<>();

    /** Creates the stack an ITEM entry gives (vanilla or custom), or null if it cannot be made. */
    @FunctionalInterface
    public interface ItemFactory {
        ItemStack create(ShopEntry entry, int amount);
    }

    /** Identifies an inventory stack: {@code tactical:<id>} for custom items, else the material key. */
    @FunctionalInterface
    public interface ItemKeys {
        String keyOf(ItemStack item);
    }

    private final ItemKeys keys;

    /** @param baseCount how many of an item key a player's base kit gives (not purchases) */
    MatchShop(GameMatch match, MatchEconomy economy, java.util.function.Function<UUID, ShopDefinition> shopOf,
              java.util.function.ToIntBiFunction<UUID, String> baseCount,
              ItemFactory factory, ItemKeys keys) {
        this.match = match;
        this.economy = economy;
        this.shopOf = shopOf;
        this.baseCount = baseCount;
        this.factory = factory;
        this.keys = keys;
    }

    public GameMatch match() {
        return match;
    }

    public MatchEconomy economy() {
        return economy;
    }

    /** The shop of this player's current kit. */
    public ShopDefinition shopOf(UUID player) {
        return shopOf.apply(player);
    }

    private ShopEntry entry(UUID player, String entryId) {
        return entryId == null ? null : shopOf.apply(player).entries().get(entryId);
    }

    // ------------------------------------------------------------------ buy requests

    /** Open requests: player -> entry ids they asked their team to buy (one per weapon until bought or cancelled). */
    private final Map<UUID, java.util.Set<String>> requests = new java.util.HashMap<>();

    public boolean requested(UUID p, String entryId) {
        return requests.getOrDefault(p, java.util.Set.of()).contains(entryId);
    }

    /** Whether the player holds anything of this entry (bought or gifted): owned items cannot be requested. */
    public boolean owns(UUID p, String entryId) {
        return carried(p, entryId) > 0;
    }

    /** Whether the player could sell this entry back right now (bought it themselves this round). */
    public boolean canSellBack(UUID p, String entryId) {
        for (Purchase pu : ledger.getOrDefault(p, List.of())) {
            if (pu.entryId().equals(entryId) && pu.round() == match.flow().round() && !pu.gifted() && pu.amount() > 0) return true;
        }
        return false;
    }

    public void addRequest(UUID p, String entryId) {
        requests.computeIfAbsent(p, k -> new java.util.LinkedHashSet<>()).add(entryId);
    }

    public boolean cancelRequest(UUID p, String entryId) {
        java.util.Set<String> s = requests.get(p);
        return s != null && s.remove(entryId);
    }

    /** End of the buy phase (or the requester died): every open request is gone. */
    public void clearRequests() {
        requests.clear();
    }

    public void clearRequests(UUID p) {
        requests.remove(p);
    }

    /** A teammate buys {@code requester}'s open request with their own money; the item is a gift. */
    public BuyResult gift(Player giver, Player requester, String entryId) {
        if (!requested(requester.getUniqueId(), entryId)) return BuyResult.REQUEST_GONE;
        if (team(giver.getUniqueId()) == null || team(giver.getUniqueId()) != team(requester.getUniqueId())
                || giver.equals(requester)) return BuyResult.NOT_TEAMMATE;
        if (!match.flow().participant(giver.getUniqueId()).map(Participant::active).orElse(false)) return BuyResult.DEAD;
        ShopEntry e = entry(requester.getUniqueId(), entryId);
        if (e == null) return BuyResult.UNKNOWN;
        BuyResult r = buyFor(requester, e, giver);
        if (r == BuyResult.OK) cancelRequest(requester.getUniqueId(), entryId);
        return r;
    }

    public java.util.Optional<ShopEntry> entryOf(UUID player, String entryId) {
        return java.util.Optional.ofNullable(entry(player, entryId));
    }

    /** The player's online teammates in this match (the player included). */
    public List<Player> teammates(Player p) {
        dev.tactical.engine.team.TeamId team = team(p.getUniqueId());
        List<Player> out = new ArrayList<>();
        for (dev.tactical.paper.match.MatchMember m : match.members()) {
            if (m.team() != team || m.virtual()) continue;
            Player t = org.bukkit.Bukkit.getPlayer(m.uuid());
            if (t != null && t.isOnline()) out.add(t);
        }
        return out;
    }

    public net.kyori.adventure.text.format.TextColor teamColor(Player p) {
        dev.tactical.engine.team.TeamId team = team(p.getUniqueId());
        return team == null ? net.kyori.adventure.text.format.NamedTextColor.WHITE : dev.tactical.paper.hud.TeamStyle.color(team);
    }

    /** Number of purchases of this entry the player still holds (for the max-carry limit). */
    public int carried(UUID player, String entryId) {
        int n = 0;
        for (Purchase p : ledger.getOrDefault(player, List.of())) if (p.entryId().equals(entryId) && p.amount() > 0) n++;
        return n;
    }

    // ------------------------------------------------------------------ buying

    public BuyResult canBuy(Player p, ShopEntry e) {
        return canBuy(p, e, p.getUniqueId());
    }

    /** {@code p} gets the item, {@code payer} pays (a teammate buying a requested weapon). */
    public BuyResult canBuy(Player p, ShopEntry e, UUID payer) {
        if (match.state() != MatchState.BUY_PHASE || match.flow().isPaused()) return BuyResult.NOT_BUY_PHASE;
        if (!match.flow().participant(p.getUniqueId()).map(Participant::active).orElse(false)) return BuyResult.DEAD;
        if (!e.enabled()) return BuyResult.DISABLED;
        if (e.kind() == ShopEntry.Kind.ABSORPTION) {
            // same or more hearts already (hearts kept from last round count as what is left of them: they can be topped up)
            if (p.getAbsorptionAmount() >= e.level() * 2 - 0.01) return BuyResult.ALREADY_OWNED;
        } else if (e.kind() == ShopEntry.Kind.ENCHANT) {
            // Limited by the ITEM, not by past purchases: a new item can always be enchanted again.
            ItemStack target = enchantTarget(p.getInventory(), e, true);
            if (target == null) {
                return enchantTarget(p.getInventory(), e, false) == null ? BuyResult.NOTHING_TO_ENCHANT : BuyResult.ALREADY_ENCHANTED;
            }
        } else if (carried(p.getUniqueId(), e.id()) >= e.maxCarry()) {
            return BuyResult.MAX_CARRY;
        }
        if (economy.balance(payer) + (payer.equals(p.getUniqueId()) ? upgradeRefund(p, e) : 0) < e.price()) return BuyResult.TOO_POOR;
        return BuyResult.OK;
    }

    /** Buying more absorption hearts replaces the hearts bought before: those are refunded (upgrade = the difference). */
    private int upgradeRefund(Player p, ShopEntry e) {
        if (e.kind() != ShopEntry.Kind.ABSORPTION) return 0;
        int sum = 0;
        for (Purchase pu : ledger.getOrDefault(p.getUniqueId(), List.of())) {
            ShopEntry other = entry(p.getUniqueId(), pu.entryId());
            if (other != null && other.kind() == ShopEntry.Kind.ABSORPTION) sum += other.price();
        }
        return sum;
    }

    /** The giver of a gifted weapon gets its price back (while still in this match). */
    private void refundGiver(Player owner, ShopEntry e, Purchase pu) {
        if (!match.isMember(pu.giver())) return;
        EconomyChange c = economy.credit(pu.giver(), e.price(), "gift_refund:" + e.id());
        match.recorder().record(EventTypes.PURCHASE, List.of(pu.giver(), owner.getUniqueId()), team(pu.giver()),
                Map.of("entry", e.id(), "gift_refund", true, "refund", c.delta(), "owner", owner.getUniqueId()));
        recordChanges(List.of(c));
        Player giver = org.bukkit.Bukkit.getPlayer(pu.giver());
        if (giver != null) {
            giver.sendMessage(dev.tactical.paper.hud.ChatStyle.line(dev.tactical.engine.pack.HudGlyphs.CHAT_MONEY,
                    net.kyori.adventure.text.format.NamedTextColor.GOLD, net.kyori.adventure.text.Component.text()
                            .append(net.kyori.adventure.text.Component.text(owner.getName(), teamColor(owner)))
                            .append(net.kyori.adventure.text.Component.text(" upgraded the " + e.name() + " you bought: +$"
                                    + String.format("%,d", e.price()) + " back", net.kyori.adventure.text.format.NamedTextColor.GOLD))
                            .build()));
            giver.playSound(giver, org.bukkit.Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
        }
    }

    private void refundAbsorption(Player p) {
        List<Purchase> list = ledger.get(p.getUniqueId());
        if (list == null) return;
        for (int i = list.size() - 1; i >= 0; i--) {
            ShopEntry other = entry(p.getUniqueId(), list.get(i).entryId());
            if (other == null || other.kind() != ShopEntry.Kind.ABSORPTION) continue;
            list.remove(i);
            EconomyChange c = economy.credit(p.getUniqueId(), other.price(), "upgrade_refund:" + other.id());
            match.recorder().record(EventTypes.PURCHASE, List.of(p.getUniqueId()), team(p.getUniqueId()),
                    Map.of("entry", other.id(), "sold_back", true, "refund", c.delta(), "reason", "upgrade"));
            recordChanges(List.of(c));
        }
    }

    public BuyResult buy(Player p, String entryId) {
        ShopEntry e = entry(p.getUniqueId(), entryId);
        if (e == null) return fail(p, entryId, BuyResult.UNKNOWN);
        BuyResult r = buyFor(p, e, p);
        if (r == BuyResult.OK) cancelRequest(p.getUniqueId(), entryId); // bought it yourself
        return r;
    }

    /** {@code p} gets entry {@code e}, {@code payer} pays; a purchase for someone else is a gift (no sell-back). */
    private BuyResult buyFor(Player p, ShopEntry e, Player payer) {
        String entryId = e.id();
        BuyResult r = canBuy(p, e, payer.getUniqueId());
        if (r != BuyResult.OK) return fail(payer, entryId, r);
        boolean gift = !payer.equals(p);
        if (e.kind() == ShopEntry.Kind.ABSORPTION && !gift) refundAbsorption(p); // the new hearts replace the old ones
        List<EconomyChange> changes = new ArrayList<>();
        if (!economy.trySpend(payer.getUniqueId(), e.price(), changes, (gift ? "gift:" : "purchase:") + e.id())) {
            return fail(payer, entryId, BuyResult.TOO_POOR);
        }
        Purchase purchase = new Purchase(e.id(), match.flow().round(), e.amount(), gift ? payer.getUniqueId() : null);
        WeaponClass cls = weaponClass(p.getUniqueId(), e);
        int weaponSlot = cls != null && singleRule(p.getUniqueId(), cls) ? replaceWeapons(p, cls, e.id()) : -1;
        if (!apply(p, e, purchase.amount())) {
            economy.credit(payer.getUniqueId(), e.price(), "refund:" + e.id()); // all-or-nothing
            return fail(p, entryId, e.kind() == ShopEntry.Kind.ENCHANT ? BuyResult.NOTHING_TO_ENCHANT : BuyResult.INVENTORY_FULL);
        }
        ledger.computeIfAbsent(p.getUniqueId(), k -> new ArrayList<>()).add(purchase);
        if (weaponSlot >= 0) moveInto(p.getInventory(), materialOf(e), weaponSlot);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("entry", e.id());
        d.put("price", e.price());
        if (gift) d.put("gifted_by", payer.getUniqueId());
        d.put("balance", economy.balance(payer.getUniqueId()));
        match.recorder().record(EventTypes.PURCHASE, List.of(p.getUniqueId()), team(p.getUniqueId()), d);
        recordChanges(changes);
        return BuyResult.OK;
    }

    /** Sells back a purchase made THIS round that is still fully owned. */
    public boolean sellBack(Player p, String entryId) {
        if (!economy.rules().sellBackSameRound() || match.state() != MatchState.BUY_PHASE || match.flow().isPaused()) return false;
        ShopEntry e = entry(p.getUniqueId(), entryId);
        List<Purchase> list = ledger.get(p.getUniqueId());
        if (e == null || list == null) return false;
        for (int i = list.size() - 1; i >= 0; i--) {
            Purchase pu = list.get(i);
            if (!pu.entryId().equals(entryId) || pu.round() != match.flow().round() || pu.gifted()) continue;
            if (e.kind() == ShopEntry.Kind.ABSORPTION) {
                if (absorptionLevel(p) != e.level() / 2 - 1) continue;
                p.removePotionEffect(org.bukkit.potion.PotionEffectType.ABSORPTION);
            } else if (e.kind() == ShopEntry.Kind.ITEM) {
                String k = e.itemKey();
                if (k == null || count(p.getInventory(), k) - baseCount.applyAsInt(p.getUniqueId(), k) < pu.amount()) continue;
                WeaponClass cls = weaponClass(p.getUniqueId(), e);
                int slot = cls == null ? -1 : firstSlot(p.getInventory(), cls);
                remove(p.getInventory(), k, pu.amount());
                if (cls != null && firstSlot(p.getInventory(), cls) < 0) restoreBaseWeapon(p, cls, slot);
            } else {
                removeEnchant(p, e);
            }
            list.remove(i);
            EconomyChange c = economy.credit(p.getUniqueId(), e.price(), "sell_back:" + e.id());
            match.recorder().record(EventTypes.PURCHASE, List.of(p.getUniqueId()), team(p.getUniqueId()),
                    Map.of("entry", e.id(), "sold_back", true, "refund", c.delta()));
            recordChanges(List.of(c));
            return true;
        }
        return false;
    }

    private BuyResult fail(Player p, String entryId, BuyResult r) {
        match.recorder().record(EventTypes.PURCHASE_FAILED, List.of(p.getUniqueId()), team(p.getUniqueId()),
                Map.of("entry", entryId, "reason", r.name()), "FAILED", RecordingSink.Priority.NORMAL);
        return r;
    }

    // ------------------------------------------------------------------ round lifecycle

    /** Round start (after the arena gave the loadout): drop expired purchases, re-deliver the rest. */
    /** Set on weapons picked up from a dead player's drop: carried into the next round, never sold back. */
    public static final org.bukkit.NamespacedKey PICKED_UP = new org.bukkit.NamespacedKey("tactical", "picked_up");

    static boolean pickedUp(ItemStack it) {
        return it != null && it.hasItemMeta() && it.getItemMeta().getPersistentDataContainer().has(PICKED_UP);
    }

    /** Picked-up weapons a survivor still had at round end, given back (replacing that kind) at the next round start. */
    private final Map<UUID, List<ItemStack>> carried = new java.util.concurrent.ConcurrentHashMap<>();

    void onRoundStart(Player p) {
        try {
            keptPurchases(p);
        } finally {
            giveCarried(p);
        }
    }

    /** Absorption hearts (in health points) a survivor had left at round end: theirs again next round, never refunded. */
    private final Map<UUID, Double> carriedAbsorption = new java.util.concurrent.ConcurrentHashMap<>();

    private void giveCarriedAbsorption(Player p) {
        Double amount = carriedAbsorption.remove(p.getUniqueId());
        if (amount == null || amount <= 0) return;
        int amplifier = Math.max(0, (int) Math.ceil(amount / 4.0) - 1);
        // next tick: after the round start reset of the player's effects
        org.bukkit.Bukkit.getScheduler().runTaskLater(org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(MatchShop.class), () -> {
            if (!p.isOnline()) return;
            p.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.ABSORPTION,
                    org.bukkit.potion.PotionEffect.INFINITE_DURATION, amplifier, false, false, true));
            p.setAbsorptionAmount(amount);
        }, 1L);
    }

    private void giveCarried(Player p) {
        giveCarriedAbsorption(p);
        List<ItemStack> weapons = carried.remove(p.getUniqueId());
        if (weapons == null) return;
        PlayerInventory inv = p.getInventory();
        for (ItemStack w : weapons) {
            WeaponClass cls = classOf(p.getUniqueId(), w.getType());
            int slot = cls == null ? -1 : removeClass(inv, cls); // replaces the base kit's / a kept weapon of that kind
            if (slot < 0) slot = inv.firstEmpty();
            if (slot >= 0) inv.setItem(slot, w.clone());
        }
    }

    private void keptPurchases(Player p) {
        List<Purchase> list = ledger.get(p.getUniqueId());
        if (list == null) return;
        int round = match.flow().round();
        int keep = economy.rules().retentionRounds();
        if (keep < 0) keep = Integer.MAX_VALUE; // -1: unused purchases never expire
        List<Purchase> kept = new ArrayList<>();
        List<Purchase> enchants = new ArrayList<>();
        // A kept melee/ranged purchase replaces the base kit's weapon of that kind (single-weapon rules).
        Map<WeaponClass, Integer> freed = new java.util.EnumMap<>(WeaponClass.class);
        for (Purchase pu : list) {
            ShopEntry e = entry(p.getUniqueId(), pu.entryId());
            WeaponClass cls = e == null || pu.amount() <= 0 || round - pu.round() > keep ? null : weaponClass(p.getUniqueId(), e);
            if (cls != null && singleRule(p.getUniqueId(), cls) && !freed.containsKey(cls)) {
                freed.put(cls, removeClass(p.getInventory(), cls));
            }
        }
        for (Purchase pu : list) {
            ShopEntry e = entry(p.getUniqueId(), pu.entryId());
            if (e == null || pu.amount() <= 0) continue;
            if (round - pu.round() > keep) {
                match.recorder().record(EventTypes.ITEM_EXPIRED, List.of(p.getUniqueId()), team(p.getUniqueId()),
                        Map.of("entry", pu.entryId(), "bought_round", pu.round()));
                continue;
            }
            if (e.kind() == ShopEntry.Kind.ABSORPTION) continue; // hearts last one round
            if (e.kind() == ShopEntry.Kind.ENCHANT) enchants.add(pu);
            else if (apply(p, e, pu.amount())) {
                kept.add(pu);
                WeaponClass cls = weaponClass(p.getUniqueId(), e);
                Integer slot = cls == null ? null : freed.remove(cls);
                if (slot != null && slot >= 0) moveInto(p.getInventory(), materialOf(e), slot);
            }
        }
        // Enchantments after items, so they land on the re-delivered armor/weapons.
        for (Purchase pu : enchants) {
            if (apply(p, entry(p.getUniqueId(), pu.entryId()), 1)) kept.add(pu);
        }
        ledger.put(p.getUniqueId(), kept);
    }

    /** Round end, survivors only: keep what is still in the inventory; used items are consumed oldest-first. */
    /**
     * Purchased items the player no longer has are used up right away (not only at round end), so something used
     * during the round can never come back next round. Only lowers amounts; enchantments and absorption untouched.
     */
    void reconcileItems(Player p) {
        List<Purchase> list = ledger.get(p.getUniqueId());
        if (list == null) return;
        Map<String, Integer> remaining = new HashMap<>();
        for (int i = list.size() - 1; i >= 0; i--) { // newest first keep their amounts
            Purchase pu = list.get(i);
            ShopEntry e = entry(p.getUniqueId(), pu.entryId());
            if (e == null || e.kind() != ShopEntry.Kind.ITEM) continue;
            String key = e.itemKey();
            int left = remaining.computeIfAbsent(key, k -> Math.max(0, count(p.getInventory(), k) - baseCount.applyAsInt(p.getUniqueId(), k)));
            int have = Math.min(left, pu.amount());
            remaining.put(key, left - have);
            if (have != pu.amount()) list.set(i, new Purchase(pu.entryId(), pu.round(), have, pu.giver()));
        }
        list.removeIf(pu -> pu.amount() <= 0);
    }

    /** The picked-up weapons a player has now are the ones carried into the next round. */
    void reconcileCarried(Player p) {
        List<ItemStack> picked = new ArrayList<>();
        for (ItemStack it : p.getInventory().getContents()) if (pickedUp(it)) picked.add(it.clone());
        if (picked.isEmpty()) carried.remove(p.getUniqueId());
        else carried.put(p.getUniqueId(), picked);
    }

    void reconcile(Player p) {
        reconcileCarried(p);
        double absorption = p.getAbsorptionAmount();
        if (absorption > 0.01) carriedAbsorption.put(p.getUniqueId(), absorption);
        else carriedAbsorption.remove(p.getUniqueId());
        List<Purchase> list = ledger.get(p.getUniqueId());
        if (list == null) return;
        Map<String, Integer> remaining = new HashMap<>();
        List<Purchase> out = new ArrayList<>(list);
        for (int i = out.size() - 1; i >= 0; i--) { // newest first keep their amounts
            Purchase pu = out.get(i);
            ShopEntry e = entry(p.getUniqueId(), pu.entryId());
            if (e == null) {
                out.remove(i);
                continue;
            }
            if (e.kind() == ShopEntry.Kind.ABSORPTION) {
                out.remove(i); // used for this round only
                continue;
            }
            if (e.kind() == ShopEntry.Kind.ENCHANT) {
                if (enchantTarget(p.getInventory(), e, false) == null) out.remove(i); // the enchanted item is gone
                continue;
            }
            String key = e.itemKey();
            int left = remaining.computeIfAbsent(key, k -> Math.max(0, count(p.getInventory(), k) - baseCount.applyAsInt(p.getUniqueId(), k)));
            int have = Math.min(left, pu.amount());
            remaining.put(key, left - have);
            out.set(i, new Purchase(pu.entryId(), pu.round(), have, pu.giver()));
        }
        out.removeIf(pu -> pu.amount() <= 0);
        ledger.put(p.getUniqueId(), out);
    }

    /** Death: every purchase is lost. (The spectator's inventory is reset at the next round start.) */
    /** Purchases of players who died this round, set aside in case they are revived (revive potion). */
    private final Map<UUID, List<Purchase>> deadLedger = new HashMap<>();

    void onDeath(UUID player) {
        List<Purchase> had = ledger.remove(player);
        if (had != null) deadLedger.put(player, had);
        carried.remove(player);
        carriedAbsorption.remove(player);
    }

    /** Revived: their purchases are theirs again (what they still have at round end carries over, as for any survivor). */
    void onRevive(UUID player) {
        List<Purchase> had = deadLedger.remove(player);
        if (had != null) ledger.put(player, had);
    }

    /** Round over: whoever is still dead lost their purchases for good. */
    void forgetDead() {
        deadLedger.clear();
    }

    /** New kits (halftime, sudden death): no picked-up weapon is carried over. */
    void clearCarried() {
        carried.clear();
        carriedAbsorption.clear();
    }

    void clearAll() {
        ledger.clear();
        deadLedger.clear();
        carried.clear();
        carriedAbsorption.clear();
    }

    // ------------------------------------------------------------------ item helpers

    /** Amplifier of the player's absorption (0 = Absorption I = 2 hearts), -1 if none. */
    static int absorptionLevel(Player p) {
        var effect = p.getPotionEffect(org.bukkit.potion.PotionEffectType.ABSORPTION);
        return effect == null ? -1 : effect.getAmplifier();
    }

    // ------------------------------------------------------------------ single melee / ranged weapon

    /** RANGED covers bows and crossbows; with the bow-and-crossbow rule they are BOW and CROSSBOW (one of each). */
    enum WeaponClass { MELEE, RANGED, BOW, CROSSBOW }

    static WeaponClass weaponClass(org.bukkit.Material m) {
        if (m == null) return null;
        String n = m.name();
        if (m == org.bukkit.Material.BOW || m == org.bukkit.Material.CROSSBOW) return WeaponClass.RANGED;
        if (n.endsWith("_SWORD") || n.endsWith("_AXE") || n.endsWith("_SPEAR") || m == org.bukkit.Material.MACE
                || m == org.bukkit.Material.TRIDENT) return WeaponClass.MELEE;
        return null;
    }

    /** The vanilla material an entry gives: its own, or that of the custom item (weapons such as the Longbow). */
    private String materialOf(ShopEntry e) {
        if (e.kind() != ShopEntry.Kind.ITEM) return null;
        if (e.material() != null) return e.material();
        return customMaterial.computeIfAbsent(e.customItem(), k -> {
            ItemStack it = factory.create(e, 1);
            return it == null ? "" : it.getType().getKey().asString();
        });
    }

    private final Map<String, String> customMaterial = new java.util.HashMap<>();

    private WeaponClass weaponClass(UUID player, ShopEntry e) {
        String m = materialOf(e);
        return m == null || m.isEmpty() ? null : classOf(player, org.bukkit.Material.matchMaterial(m));
    }

    /** The weapon class for this player's kit rules (bow and crossbow apart with the bow-and-crossbow rule). */
    private WeaponClass classOf(UUID player, org.bukkit.Material m) {
        WeaponClass c = weaponClass(m);
        if (c != WeaponClass.RANGED) return c;
        ShopDefinition.Rules r = shopOf.apply(player).rules();
        if (r == null || !r.bowAndCrossbow()) return c;
        return m == org.bukkit.Material.CROSSBOW ? WeaponClass.CROSSBOW : WeaponClass.BOW;
    }

    private boolean singleRule(UUID player, WeaponClass cls) {
        ShopDefinition.Rules r = shopOf.apply(player).rules();
        return r == null || (cls == WeaponClass.MELEE ? r.singleMelee() : r.singleRanged()); // one bow AND one crossbow
    }

    /**
     * Before buying a weapon of {@code cls}: weapons of that kind bought this round are sold back (refunded), older
     * purchases and the base kit's weapon are removed. Returns the hotbar/inventory slot the first one was in (-1).
     */
    private int replaceWeapons(Player p, WeaponClass cls, String buying) {
        int slot = firstSlot(p.getInventory(), cls);
        List<Purchase> list = ledger.getOrDefault(p.getUniqueId(), List.of());
        for (Purchase pu : new ArrayList<>(list)) {
            ShopEntry old = entry(p.getUniqueId(), pu.entryId());
            if (old == null || old.id().equals(buying) || weaponClass(p.getUniqueId(), old) != cls) continue;
            if (pu.gifted() && pu.amount() > 0) { // upgrading a gift: the teammate who paid for it gets the money back
                refundGiver(p, old, pu);
                remove(p.getInventory(), old.itemKey(), pu.amount());
                List<Purchase> l = ledger.get(p.getUniqueId());
                if (l != null) l.remove(pu);
                continue;
            }
            if (pu.round() == match.flow().round() && sellBack(p, old.id())) continue; // refunded and removed
            remove(p.getInventory(), old.itemKey(), pu.amount());
            List<Purchase> l = ledger.get(p.getUniqueId());
            if (l != null) l.remove(pu);
        }
        removeClass(p.getInventory(), cls); // whatever is left (the base kit's weapon)
        return slot;
    }

    /** A sold weapon leaves the player without one of that kind: the base kit's weapon of that kind comes back. */
    private void restoreBaseWeapon(Player p, WeaponClass cls, int preferredSlot) {
        PlayerInventory inv = p.getInventory();
        for (Map.Entry<Integer, ItemStack> en : baseItems.apply(p.getUniqueId()).entrySet()) {
            ItemStack it = en.getValue();
            if (classOf(p.getUniqueId(), it.getType()) != cls) continue;
            int slot = preferredSlot >= 0 && inv.getItem(preferredSlot) == null ? preferredSlot
                    : en.getKey() < 36 && inv.getItem(en.getKey()) == null ? en.getKey() : inv.firstEmpty();
            if (slot >= 0) inv.setItem(slot, it);
            return;
        }
    }

    private int firstSlot(PlayerInventory inv, WeaponClass cls) {
        UUID player = ((Player) inv.getHolder()).getUniqueId();
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it != null && classOf(player, it.getType()) == cls) return i;
        }
        return -1;
    }

    /** Removes every weapon of that kind from the inventory; returns the slot of the first one (-1 if none). */
    private int removeClass(PlayerInventory inv, WeaponClass cls) {
        UUID player = ((Player) inv.getHolder()).getUniqueId();
        int first = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || classOf(player, it.getType()) != cls) continue;
            if (first < 0) first = i;
            inv.setItem(i, null);
        }
        return first;
    }

    /** Puts the (just given) weapon into {@code slot}, swapping with whatever is there. */
    private static void moveInto(PlayerInventory inv, String material, int slot) {
        org.bukkit.Material m = material == null ? null : org.bukkit.Material.matchMaterial(material);
        if (m == null || slot < 0) return;
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || it.getType() != m || i == slot) continue;
            ItemStack there = inv.getItem(slot);
            inv.setItem(slot, it);
            inv.setItem(i, there);
            return;
        }
    }

    private boolean apply(Player p, ShopEntry e, int amount) {
        PlayerInventory inv = p.getInventory();
        if (e.kind() == ShopEntry.Kind.ABSORPTION) { // Absorption I/II/III = 2/4/6 hearts, until used up or the round ends
            p.removePotionEffect(org.bukkit.potion.PotionEffectType.ABSORPTION);
            p.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.ABSORPTION,
                    org.bukkit.potion.PotionEffect.INFINITE_DURATION, e.level() / 2 - 1, false, false, true));
            return true;
        }
        if (e.kind() == ShopEntry.Kind.ENCHANT) {
            ItemStack target = enchantTarget(inv, e, true);
            Enchantment ench = enchantment(e);
            if (target == null || ench == null) return false;
            target.addUnsafeEnchantment(ench, e.level());
            return true;
        }
        ItemStack item = factory.create(e, Math.max(1, amount));
        if (item == null) return false;
        EquipmentSlot armorSlot = item.getType().getEquipmentSlot();
        if (armorSlot.isArmor()) {
            ItemStack current = inv.getItem(armorSlot);
            // empty, or the team's leather (everyone wears it): bought armour goes straight on
            if (current == null || current.getType().isAir() || current.getType().name().startsWith("LEATHER_")) {
                inv.setItem(armorSlot, item);
                return true;
            }
        }
        return inv.addItem(item).isEmpty();
    }

    /** Match items never break and show no durability bar; weapons and armor get the standard lore. */
    public static ItemStack prepare(ItemStack item) {
        if (item.getType().getMaxDurability() > 0) item.setData(DataComponentTypes.UNBREAKABLE);
        dev.tactical.paper.arena.Placeables.decorate(item); // adventure mode: may break / place player blocks
        return dev.tactical.paper.item.ItemLore.decorate(item);
    }

    /** First item the enchantment applies to; with {@code needsUpgrade} only items below the purchased level. */
    private ItemStack enchantTarget(PlayerInventory inv, ShopEntry e, boolean needsUpgrade) {
        Enchantment ench = enchantment(e);
        for (ItemStack i : inv.getContents()) {
            if (i == null || !e.appliesTo().contains(i.getType().getKey().asString())) continue;
            if (!needsUpgrade || ench == null || i.getEnchantmentLevel(ench) < e.level()) return i;
        }
        return null;
    }

    private void removeEnchant(Player p, ShopEntry e) {
        Enchantment ench = enchantment(e);
        if (ench == null) return;
        for (ItemStack i : p.getInventory().getContents()) {
            if (i != null && e.appliesTo().contains(i.getType().getKey().asString()) && i.getEnchantmentLevel(ench) >= e.level()) {
                i.removeEnchantment(ench);
                return;
            }
        }
    }

    static Enchantment enchantment(ShopEntry e) {
        NamespacedKey k = e.enchantment() == null ? null : NamespacedKey.fromString(e.enchantment());
        return k == null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(k);
    }

    int count(PlayerInventory inv, String key) {
        int n = 0;
        for (ItemStack i : inv.getContents()) {
            if (i != null && !i.getType().isAir() && !pickedUp(i) && key.equals(keys.keyOf(i))) n += i.getAmount(); // picked-up weapons are no purchase
        }
        return n;
    }

    /** Removes up to {@code amount} of an item, taking from the main inventory before armor slots. */
    private void remove(PlayerInventory inv, String key, int amount) {
        ItemStack[] c = inv.getContents();
        for (int pass = 0; pass < 2 && amount > 0; pass++) {
            for (int i = 0; i < c.length && amount > 0; i++) {
                boolean armorSlot = i >= 36 && i <= 39;
                if (c[i] == null || c[i].getType().isAir() || pickedUp(c[i]) || !key.equals(keys.keyOf(c[i])) || (pass == 0) == armorSlot) continue;
                int take = Math.min(amount, c[i].getAmount());
                amount -= take;
                if (take == c[i].getAmount()) inv.setItem(i, null);
                else c[i].setAmount(c[i].getAmount() - take);
            }
        }
    }

    // ------------------------------------------------------------------ hotbar layouts

    private static final String BOMB_KEY = "tactical:bomb";

    /** Per player: what each hotbar slot held (item key, null = empty) when they last arranged / survived a round. */
    private final Map<UUID, String[]> layouts = new HashMap<>();

    /**
     * Remembers the player's hotbar order (shop closed, or round survived). An empty slot KEEPS the item it held
     * before (used up or lost), unless that item is now in another hotbar slot: so a used shot or a re-bought weapon
     * returns to its old slot.
     */
    public void rememberLayout(Player p) {
        String[] now = new String[9];
        for (int i = 0; i < 9; i++) {
            ItemStack it = p.getInventory().getItem(i);
            if (it == null || it.getType().isAir()) continue; // empty slot (no key: looking one up would fail)
            String k = this.keys.keyOf(it);
            now[i] = BOMB_KEY.equals(k) ? null : layoutKey(p.getUniqueId(), it); // the bomb changes hands every round: never part of a layout
        }
        String[] before = layouts.get(p.getUniqueId());
        if (before != null) {
            List<String> present = java.util.Arrays.asList(now.clone());
            for (int i = 0; i < 9; i++) {
                if (now[i] == null && before[i] != null && !present.contains(before[i])) now[i] = before[i];
            }
        }
        layouts.put(p.getUniqueId(), now);
    }

    /**
     * The key a hotbar layout remembers an item by: weapons by their kind (one melee slot, one ranged slot; bow and
     * crossbow apart with the bow-and-crossbow rule), so whichever melee weapon you have next round takes the melee
     * weapon's slot (a stone sword's slot gets the wooden dagger after a death); everything else by its item key.
     */
    public String layoutKey(UUID player, ItemStack it) {
        WeaponClass cls = it == null ? null : classOf(player, it.getType());
        return cls != null ? "weapon:" + cls.name().toLowerCase(java.util.Locale.ROOT) : keys.keyOf(it);
    }

    /** Hotbar slot the player keeps this item in (-1 = none remembered). */
    public int rememberedSlot(UUID player, String key, java.util.function.IntPredicate usable) {
        String[] layout = layouts.get(player);
        if (layout == null || key == null) return -1;
        for (int i = 0; i < 9; i++) if (key.equals(layout[i]) && usable.test(i)) return i;
        return -1;
    }

    String keyOf(ItemStack item) {
        return keys.keyOf(item);
    }

    /** New kits (halftime, sudden death): layouts start over. */
    void clearLayouts() {
        layouts.clear();
    }

    /**
     * Round start, after the base kit and kept purchases were given: every remembered slot gets its item back. A slot
     * whose item is gone (lost by dying) stays EMPTY; other items fill the slots that were empty in the layout, then
     * the main inventory, and only then the reserved slots.
     */
    void applyLayout(Player p) {
        String[] layout = layouts.get(p.getUniqueId());
        if (layout == null) return;
        PlayerInventory inv = p.getInventory();
        List<ItemStack> pool = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || it.getType().isAir() || BOMB_KEY.equals(keys.keyOf(it))) continue; // the bomb stays put
            pool.add(it);
            inv.setItem(i, null);
        }
        boolean[] reserved = new boolean[9];
        for (int i = 0; i < 9; i++) {
            if (layout[i] == null || inv.getItem(i) != null) continue;
            reserved[i] = true;
            for (int j = 0; j < pool.size(); j++) {
                if (layout[i].equals(layoutKey(p.getUniqueId(), pool.get(j)))) {
                    inv.setItem(i, pool.remove(j));
                    break;
                }
            }
        }
        List<Integer> free = new ArrayList<>();
        for (int i = 0; i < 9; i++) if (!reserved[i]) free.add(i);
        for (int i = 9; i < 36; i++) free.add(i);
        for (int i = 0; i < 9; i++) if (reserved[i] && inv.getItem(i) == null) free.add(i); // last resort
        for (ItemStack it : pool) {
            while (!free.isEmpty() && inv.getItem(free.get(0)) != null) free.remove(0);
            if (free.isEmpty()) {
                inv.addItem(it);
                continue;
            }
            inv.setItem(free.remove(0), it);
        }
    }

    // ------------------------------------------------------------------ recording

    void recordChanges(List<EconomyChange> changes) {
        for (EconomyChange c : changes) {
            if (c.delta() == 0) continue;
            match.recorder().record(EventTypes.ECONOMY_CHANGE, List.of(c.player()), team(c.player()),
                    Map.of("delta", c.delta(), "balance", c.balance(), "reason", c.reason()));
        }
    }

    private dev.tactical.engine.team.TeamId team(UUID id) {
        return match.member(id).map(MatchMember::team).orElse(null);
    }
}
