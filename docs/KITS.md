# Kits: base kit and shop

Each kit is one file, `plugins/Tactical/kits/<id>.yml`, holding:
- **base-kit**: the items every player of that kit gets at the start of EVERY round (not purchases; never lost or
  sold). `slot`: 0-8 hotbar, 9-35 inventory, `helmet`/`chestplate`/`leggings`/`boots`/`offhand`, or `auto`. Each
  item is either `material:` (vanilla, made unbreakable with standard lore) or `item:` (custom item from items/*.yml).
- **shop**: the kit's own shop, the same on every map (map shops no longer exist; a map's `shop:` key is ignored).
  Categories with fixed places in the shop screen: `melee` (up to 5 entries, row 1), `utility` (up to 3, row 3),
  `ranged` (up to 5, row 5), `absorption` (up to 3, right column, top to bottom) and `arrows` (1, bottom right).
  Fewer entries are centred in their row. Entries give an item (`give:`), enchant a held item (`enchant:`) or give
  absorption hearts for the round (`absorption: { hearts: 2 | 4 | 6 }` = Absorption I/II/III; a lower or equal tier
  cannot be bought on top of a higher one). `model:` sets the icon's item model, e.g. `tactical:absorption_1`.

```yaml
schema-version: 2
id: medic
name: "Medic"
description: "Keeps the team alive."
category: support      # kit menu row: defense, damage or support (bundled kits default to their own)
icon: { material: golden_apple, model: "tactical:kit_icon_medic" }   # model = logo from the resource pack
enabled: true
icon: { material: golden_apple }
base-kit:
  - { slot: 0, material: wooden_sword }
  - { slot: 1, material: wooden_pickaxe }
  - { slot: 2, item: heal_shot }
shop:
  melee:
    iron_sword: { name: "Iron Sword", price: 750, max: 1, give: { material: iron_sword } }
    sharpness: { name: "Sharpness I", price: 800, max: 1, enchant: { enchantment: sharpness, level: 1, applies-to: [iron_sword] } }
  utility:
    heal_shot: { name: "Shot of Healing", price: 300, max: 1, give: { item: heal_shot } }
  ranged:
    bow: { name: "Bow", price: 500, max: 1, give: { material: bow } }
```
`/game reload kits` applies changes. Purchases and money reset at halftime (`economy/economy.yml → halftime`), when
players pick their second-half kit; the shop always follows the player's current kit.

## Shop screen
The shop is drawn with three background textures and an icon (in the resource pack under
`assets/tactical/textures/gui/`: `shop_header.png`, `shop_body.png`, `shop_footer.png`, `shop_icon.png`; put your
own PNG at the same path under `resourcepack/` to replace one, same size). The header shows the icon and "SHOP" in
Pinch, and your money ("$1,234" in Pinch, right-aligned in the header bar). The money is an item (pack model
`tactical:money` in the top-right slot) whose characters are drawn up into the header, each at its own pixel offset,
so it updates live without reopening the shop. The CONFIRM button over the footer's recess (drawn 3 slots
wide from inventory row 3, column 4, onto the recess) closes the shop and applies the hotbar; Escape does the same. The vanilla chest
background is invisible (transparent `gui/container/generic_54.png`) and the "Inventory" label of chest screens is
blanked in every language, so only the custom screen shows.

### Arranging the hotbar in the shop
While the shop is open, the visible inventory row (the slots in the footer texture) holds your hotbar: drag and
click items within that row to reorder them. When the shop closes (door, Escape, or the buy phase ending), that row
becomes your hotbar in the new order. Items bought while the shop is open appear in that row too. Only plain moves
inside the row are allowed (no shift-click, number keys, double-click or dropping).
The order is remembered for the rest of the half: it is saved when the shop closes and at the end of every round you
survive (so changes made during the round count too), and applied at the start of each round after the base kit and
kept purchases are given. A slot whose item is gone (used up, or lost by dying) stays empty and keeps remembering that
item: buying it again puts it straight back into that slot (in the shop row while the shop is open, and at round
start). A slot forgets only when the item shows up in another hotbar slot or another item takes its place. Other new
items fill the slots that were empty, then the inventory. The bomb is never part of a layout. Layouts reset at halftime and before sudden death (new kits).


## Kit menu

The kit selection screen is drawn like the shop (title glyphs + slots on the frames):

- Red box (chest row 1): the red team's picks. Blue box (your inventory's top row): the blue team's picks.
- Rows 3-5: one row per `category` (Defense, Damage, Support): the category icon in column 1, up to six kits.
- Footer: vote to skip in the small square (hotbar slot 2) and the LOCK IN / LOCKED button (hotbar slots 4-6).
- Your inventory is put aside while the menu is open and given back when it closes.

## Bundled kits

Every kit's base kit is a wooden sword and pickaxe plus the items below; its UTILITY shop is the three entries listed
(melee, ranged, absorption and arrows are shared: melee is Stone Sword $300 -> Stone Great Sword $600 -> Wooden Axe
$750 plus Sharpness I $800 / Knockback II $600; ranged is Bow $500, Crossbow $700, Punch II $600, Longbow $650,
Compound Crossbow $600; Arrows x6 $100. Weapons: `items/weapons.yml`). The Marksman's shop has
`bow-and-crossbow: true`: one bow (or Longbow) AND one crossbow (or Compound Crossbow).

Buy requests (melee and ranged rows): right-click sells back what you bought yourself this round; otherwise it
REQUESTS the item (items you already own, e.g. gifted ones, cannot be requested), and right-clicking it again cancels
the request. Teammates get "<name> requests <item> ($price) [ACCEPT]": hovering the item name shows its tooltip, the
ACCEPT button (the forfeit vote's texture, `/buyrequest <uuid> <entry>`) buys it for you with THEIR money. A request
stands until someone buys it, you buy it yourself, you cancel it, you die or the buy phase ends. Gifted items can never
be sold back; upgrading one (buying another weapon of that kind) gives its price back to the teammate who paid for
it. After a death the gift is lost, so a later upgrade refunds nobody.

| Kit | Category | Base kit | Utility shop (max buys) |
|---|---|---|---|
| Bruiser | Defense | Golden Apple, Shot of Cleansing | Splash Potion of Harming (1), Construction Blocks x4 (3), Smoking Timed Throwable Potion of Blindness (3) |
| Tactician | Defense | 2x Throwable Potion of Mining Fatigue (mining only), Shot of Cleansing | Cobwebs x2 (3), Lingering Timed Throwable Potion of Harming x2 (1), Shot of Regeneration (1) |
| Marksman | Damage | Throwable Potion of Glowing | Spectral Arrows x2 (3), Throwable Potion of Flashing (2), Timed Throwable Potion of Harming (2) |
| Recon | Damage | 2x Throwable Potion of Glowing | Timed Throwable Potion of Poison (2), Shot of Regeneration (1), Shot of Speed (2) |
| Initiator | Damage | Potion of Speed (30 s) | Shot of Invisibility (1), Shot of Knockback (2), Timed Throwable Potion of Flashing (2) |
| Medic | Support | 3x Throwable Potion of Healing | Throwable Potion of Weakness (1), Throwable Potion of Cleansing (2), Smoking Timed Throwable Potion of Healing (2) |
| Specialist | Support | Potion of Jump Boost (30 s), Throwable Potion of Cleansing | TNT x2 (2), Construction Blocks x4 (3), Timed Throwable Potion of Blindness (2) |

Kit files from older versions (schema 6 and older) are replaced by these after a backup to `backups/config/`.

### Placeable blocks
Construction blocks (infested stone, renamed), cobwebs and TNT can be placed anywhere on the map during a live round
(match items carry the adventure-mode "can place on / can break" data, hidden from the tooltip). Players can only
break blocks players placed this round (no drops, no silverfish); the map itself stays protected and every placed
block is gone at the next round. Placed TNT lights at once (4 s) as a normal TNT entity: a red countdown floats above it
(no shadow, always facing you, hidden behind walls); your team sees the regular TNT texture, opponents a look-alike
with the enemy texture (the pack draws `tnt[unstable=true]` with it). Its explosion hurts players like vanilla TNT (no friendly fire; the placer
can hurt themselves) and only breaks placed blocks, never the map. A TNT still ticking when the round ends is removed.

## Shop rules

`shop.rules: { single-melee: true, single-ranged: true }` (both default to true): a player holds at most one melee
weapon (swords, axes, spears, mace, trident) and one ranged weapon (bow, crossbow). Buying one replaces the one they
have, in the same slot: a weapon bought this round is sold back (refunded), an older purchase or the base kit's weapon is
just removed. At the next round start a kept weapon replaces the base kit's one. Enchantments bought for the replaced
weapon are lost with it.

## Editing kits in game (`/game kits`)
Permission `tactical.admin.kits`. `/game kits` lists every kit; `/game kits <id>` opens one.
- **Kit editor**: toggle enabled, change the category (kit menu row), and edit the base kit: "Load base kit into my
  hotbar" puts it in your hotbar (replacing what is there), rearrange or swap items, then "Set base kit from my hotbar"
  takes hotbar slots 1-9 (custom items are kept as custom items; armour / offhand / inventory slots stay as they are).
- **Shop prices** (from the kit editor): every entry of the kit's shop by row; left / right-click +$50 / -$50,
  shift-left max buys +1 (back to 1 after 10), shift-right enable / disable.
- Nothing changes until **Save**: it writes `kits/<id>.yml` (comments are kept; short `{ ... }` entries are written out
  as blocks) and reloads the kits, so running shops use the new prices at once. "Discard changes" reloads the editor.

## Kit tooltips
In the kit menu, each kit's tooltip lists its **Starting utility** (base-kit items, weapons and tools left out) and
its **Buyable utility** (the utility row of its shop, with `xN` = how many times it can be bought). Each line has a
small icon (`pack/hud/lore/`): potions are the bottle with the liquid overlay tinted in the potion's colour, and an
amount above 1 is drawn over the icon's corner like in the hotbar. Kit icons with an item model use paper underneath,
so their tooltip never shows weapon or food stats.

Weapons (vanilla and `type: weapon`) show their damage as a usage line instead of the vanilla attribute lines:
"[left-click] > Left-Click to Deal 2.5 [heart]" (melee), "[right-click] > Right-Click to Shoot 3 [heart]" (bow at full
draw), crossbows "Hold Right-Click to Load" then "Right-Click to Shoot 4.5 [heart]", in hearts. Main-hand-only weapons
(`offhand: false`) add a red "Cannot be held in the offhand" line (description lines mentioning the offhand are left out).

## Match tab list
Players in a match see a scoreboard made of fake tab rows (two columns of 20: your team left, the opponents right):
the team row (banner, team name, kills / deaths / assists icons, "$"), then one row per player with their head, their
kit's icon, name and the numbers (dead: the head turns into a skull and the name goes grey). Opponents' money is
frozen during the buy phase. The footer shows the mode, the round and the round breakdown.

The header, empty rows and dead players' heads use an invisible head: a skin whose head is the colour #25281E, which
the pack's GUI shader does not draw. One is built in; to use another, set it in `plugins/Tactical/hud/tab.yml`:
```yaml
blank-skin:
  value: "<base64 textures value>"
  signature: "<its signature>"
```
To make one: upload `docs/blank_head_skin.png` (64x64, all #25281E, no hat layer) on mineskin.org (classic arms,
any visibility) and copy the texture **value** and **signature** it shows into the file, then restart.


## Shared weapon shop (kits schema 9)
Every kit starts with a **Wooden Dagger**, a **Bow** and **4 arrows** (plus its own items). The melee, ranged and
absorption rows are the same in every kit:

| Melee | Price | Ranged | Price | Absorption | Price |
|---|---|---|---|---|---|
| Stone Dagger | 500 | Punch Bow (Punch I) | 400 | 2 hearts | 400 |
| Wooden Sword | 800 | Crossbow (3.5 hearts) | 1600 | 4 hearts | 700 |
| Wooden Sword (Knockback I) | 1200 | Multishot Crossbow (3.5 hearts) | 2000 | 6 hearts | 1000 |
| Wooden Axe | 1600 | Compound Crossbow (4.5 hearts) | 1500 | | |
| Stone Sword | 3000 | Longbow (2 s draw, 7.5 hearts) | 3000 | | |

Each kit's utility row adds up to 650-850 when every item is bought to its max (prices rounded to 50).
The enchanted weapons are their own items (items/weapons.yml, `enchantments:`), so they never mix up with the plain
ones when purchases are kept. Shop entries can also give enchanted items directly:
`give: { material: bow, enchantments: { punch: 1 } }`.

## Roster (kits schema 12)
Every kit: wooden dagger (slot 1), plain wooden pickaxe (2), its free utility (3), bow (5), 4 arrows (9), and the
shared melee / ranged / absorption / arrows shop. Utility shop (price, how many a player may carry):

| Group (menu row) | Kit | Free | Utility shop |
|---|---|---|---|
| Duelist (damage) | Vanguard | Regen Shot (4 hearts) | Resistance Shot 3s (200, 1) · Golden Apple (250, 1) · Construction Blocks x2 (100, 2) |
| | Blitz | Speed I Shot 3s | Speed I Shot 3s (150, 1) · Recalling Shot (250, 1) · Knockback Throwable (200, 1) |
| | Fang | Siphoning Throwable | Weaving Throwable (300, 1) · Flashing Timed 3s (150, 2) · Mimic Shot (250, 1) |
| | Phantom | Invisibility Shot 5s | Invisibility Shot 5s (200, 1) · Harming II Splash (200, 1) · Mirage Shot (300, 1) |
| Strategist (support) | Recon | 2x Glowing Throwable 6s | Concussion Smoke 4s (400, 2) · Cleansing Throwable (150, 1) · Knockback Shot (300, 1) |
| | Beacon | Speed Timed Throwable 3s | Regeneration II Pulsing: 5 pulses of 1 heart = 5 hearts (200, 2) · Flashing Timed 3s (250, 2) · Hovering Timed 3s (300, 1) |
| | Alchemist | Tethering Throwable 3s | Harming II Pulsing (350, 1) · Cleansing Throwable (150, 2) · Jump Boost II Potion (300, 1) |
| | Pulse | Regen Shot (4 hearts) | Healing Throwable, 4 hearts (200, 2) · Flashing Timed 3s (200, 2) · Vulnerability Timed 3s (250, 1) |
| Guardian (defense) | Bastion | Pocket Wall | Freezing Stationary 3s (200, 2) · Slowness II Lingering 10s (300, 2) · Constraining Detonatable 5s (250, 1) |
| | Sentinel | Tethering Stationary 3s | Glowing Stationary 10s (250, 1) · Cobwebs x2 (100, 2) · TNT (300, 1) |
| | Haze | 2x Slowness Smoke 10s | Blindness Timed 3s (150, 2) · Wind Charge (150, 2) · Tethering Timed 3s (200, 1) |
| | Null | 2x Vulnerability Smoke 10s | Cleansing Throwable (150, 2) · Freezing Detonatable 3s (200, 1) · Harming Lingering 7.5s (300, 1) |

Icons: Vanguard, Blitz, Recon, Beacon, Pulse, Bastion and Sentinel reuse the old kit logos (Bruiser, Initiator, Recon,
Tactician, Medic, Specialist, Marksman); Fang, Phantom, Alchemist, Haze and Null show a placeholder item until they
get their own art (`icon.model` in the kit file). Items that did not exist yet are in `items/kit_roster.yml`
(including the Pocket Wall: a 3x3 wall of construction blocks 2 blocks in front of you, `type: pocket_wall`; while you
hold it, see-through blocks preview where it goes; it snaps to 8 directions, so it can stand at 45 degrees,
`diagonal: false` for 4).
Upgrading from kits schema 10: the old kit files are backed up and replaced (Recon) or removed (the retired kits).

Kits schema 12 (in-place migration, prices edited in the kit editor stay):
- every kit gets a plain wooden pickaxe instead of the iron Efficiency II one;
- Stone Dagger 800 and Wooden Sword 500 (prices swapped);
- Compound Crossbow 2400 (above the Crossbow 1600 and the Multishot 2000);
- the Pulsing Potion of Regeneration heals 4 hearts.

## Roster (kits schema 13)
Kit ids and file names are unchanged (`kits/<id>.yml`); only the names shown changed. Older kit files are replaced by
these defaults; the old ones are backed up to `backups/config/`.

| Group | Kit (id) | Free | Utility shop (price, max) |
|---|---|---|---|
| Duelist | Charger (`vanguard`) | Regen Shot (4 hearts) | Resistance II Shot 3s (250, 1) · Golden Apple (200, 1) · Cleansing Shot (100, 2) |
| | Initiator (`blitz`) | Speed II Shot 3s | Speed II Shot 3s (150, 1) · Recalling Detonatable (250, 1) · Knockback Throwable (200, 1) |
| | Viper (`fang`) | Siphoning Throwable | Weaving Throwable (300, 1) · Flashing Timed 3s (150, 2) · Mimic Shot (350, 1) |
| | Phantom (`phantom`) | Mirage Shot | Invisibility Shot 5s (300, 2) · Harming Splash (200, 1) · Illusion Throwable 5s (150, 1) |
| Strategist | Recon (`recon`) | 2x Glowing Throwable 6s | Seeking Smoking Potion 5s (300, 2) · Cleansing Throwable (150, 2) · Spectral Arrows x6 (100, 2) |
| | Radiant (`beacon`) | Speed Timed Throwable 3s | Regeneration Pulsing (200, 2) · Flashing Throwable 3s (200, 2) · Hovering Timed 3s (300, 1) |
| | Alchemist (`alchemist`) | Tethering Throwable 3s | Harming Pulsing (350, 1) · Cleansing Throwable (150, 2) · Jump Boost II Potion (250, 1) |
| | Medic (`pulse`) | Regen Shot (4 hearts) | Healing Throwable 4 hearts (200, 2) · Flashing Timed 3s (200, 2) · Vulnerability Timed 3s (250, 1) |
| Guardian | Warden (`bastion`) | Pocket Wall | Freezing Stationary 2s (250, 1) · Slowness II Lingering 10s (300, 2) · Constraining Stationary 5s (250, 1) |
| | Sentinel (`sentinel`) | Tethering Stationary 4s | Glowing Stationary 10s (250, 1) · Cobwebs x2 (100, 2) · TNT (200, 2) |
| | Shrouder (`haze`) | 2x Vulnerability Smoking 10s | Blindness Timed 3s (200, 2) · Knockback Shot (150, 1) · Tethering Timed 3s (200, 1) |
| | Nullifier (`null`) | 2x Slowness Smoking 10s | Cleansing Throwable (150, 2) · Freezing Stationary 2s (250, 1) · Harming Lingering 7.5s (300, 1) |

New items for this roster are in `items/kit_utility.yml`:
- `resistance_ii_shot`, `speed_ii_shot_3s`, `harming_i_splash_potion`, `illusion_throwable_potion_5s`;
- `seeking_smoking_timed_throwable_potion` (opponents entering the smoke glow for 5 s);
- `flashing_throwable_potion_3s`, `harming_i_pulsing_potion`;
- `freezing_stationary_potion_2s`, `constraining_stationary_potion`, `tethering_stationary_potion_4s`.

Kits schema 14: each kit uses its own icon, `tactical:kit_icon_<name>` (charger, initiator, viper, phantom, recon, radiant,
alchemist, medic, warden, sentinel, shrouder, nullifier), with a locked variant drawn by hand.
