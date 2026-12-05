# Custom items

Custom items live in `plugins/Tactical/items/*.yml` (any number of files, each with an `items:` map; ids must be
unique across files). `/game reload items` reloads them; `/game item list` lists them and
`/game item give <id> [amount]` gives one to yourself (permission `tactical.admin.items`).

## Shots (`type: shot`)
- **Right-click:** applies the shot's effects to yourself.
- **Left-click (punch) a player:** a *positive* shot on a **teammate**, or a *negative* shot on an **opponent**,
  applies the effects to them and deals no damage. Any other punch is just a normal punch.
- One shot is used per application. All shots share one cooldown (`cooldown-ticks`, default 20 = 1 s), shown as the
  cooldown sweep on every shot in the hotbar.
- Only during a live round, by and on alive players of the same match.
- The target gets a ring of particles in the shot's `color`, and (with `trail: true`) particles around them while
  the effect lasts.
- A shot never mixes positive and negative effects (the file is rejected if it does).

```yaml
items:
  speed_shot:
    type: shot
    material: potion            # potion bottles are tinted with 'color'; any item works
    name: "<white>Shot of Speed"
    description:                # MiniMessage, green by default; <duration> and <level> are filled in
      - "Increase your movement speed by <white>40%</white>"
      - "for <white><duration></white>."
    ring-radius: 0.8
    trail: true
    cooldown-ticks: 20
    effects:
      - { type: potion, effect: speed, level: 2, duration-ticks: 36 }
```


## Effect colours
Every item uses the VANILLA colour of its FIRST effect (bottle liquid, particles, bursts, clouds, smoke, the health-bar
tint), so e.g. a Speed shot, a Speed smoke and a Speed potion all share the vanilla Speed cyan `#33ebff`. Custom
effects: Cleansing `#e8f4ff`, Flashing `#ffffff`, Knockback `#d0a050`. Dust particles in these colours keep (almost)
their exact colour: the pack's particle shader undoes most of vanilla's random darkening / tint per particle (colours
set with `color:` that are not in the list keep the vanilla variation). An item may still set `color:` to override.

## Timed potions (`type: timed_potion`, formerly `throwable`)
Right-click throws it with snowball physics (the elytra whoosh follows it). It drops where it first hits a block or a
player and bursts `fuse-ticks` later (default 40 = 2 s). Left-click lights the fuse in your hand (`prime-ticks`,
default 100 = 5 s); the fuse keeps burning when thrown, so it can burst in the air, or in your hand if held too long.
The burst (one of three explosion sounds, a dust cloud in the item's `color`) applies the effects to every player within
`radius` blocks (default 5) (walls do not block it): opponents for a negative item, teammates and the thrower for a positive
one. The thrower hears one "pling" if it hit anyone. While the fuse burns, the item shows fuse frames 1-5 over the
fuse's length (item model `tactical:timed_throwable`, liquid tinted with `color`). Examples: `items/throwables.yml`.

Sounds: `tactical:throwable.explode` (3 mono variants, fading with distance, audible up to 32 blocks),
`tactical:throwable.travel` (repeated while it flies), `tactical:throwable.fuse_5s_1..10` (a lit fuse in ten 0.5 s
pieces, each played on whatever carries it: the hand, then the potion in the air or on the ground) and
`tactical:throwable.fuse_2s` (after landing, if it was not lit), all mono at low volume so they fade with
distance. Shots play `tactical:shot.use` (mono) on the target.

## Throwable potions (`type: throwable_potion`)
Thrown like a timed potion, but bursts the moment it hits a block or any player (teammates included), with `radius`
4 by default. No fuse and no priming (left-click does nothing). Item model `tactical:throwable_potion` (liquid tinted
with `color` + bottle). Examples: `items/throwable_potions.yml`.

## Timed lingering potions (`type: timed_lingering_potion`)
Thrown and timed like a timed potion but cannot be primed (left-click does nothing; the fuse starts on the first hit);
item model `tactical:timed_lingering` with its own fuse frames. Its burst leaves a cloud (`cloud-radius`, default 2.5, for
`cloud-ticks`, default 200 = 10 s): a plain vanilla area-effect cloud in the item's colour (vanilla look, half-second
wait, vanilla "standing in it" check). The plugin takes over its effect: it applies the item's effects at most once a
second to everyone standing in it (opponents and the thrower for a negative item, teammates and the thrower for a
positive one); the effect sound only plays on a player's first application. Sounds: `tactical:throwable.cloud_start`
(burst), `cloud_loop` (repeats every 4 s), `cloud_end`. Examples: `items/lingering_potions.yml`.

## Timed smoke potions (`type: timed_smoke_potion`)
Thrown and timed like a timed potion, no priming. The burst leaves a smoke (`cloud-radius`, default 3, for
`cloud-ticks`, default 300 = 15 s): a hollow shell of big dust particles in the item's `color` (you can see inside
it from inside, not out; players inside also get a second, slightly smaller layer so it has no holes from inside), sent with the
"force" flag so they show even with particles set to minimal (kept to a few hundred at a time for slow PCs).
Entering the smoke (a sphere of `cloud-radius`) gives the effects once per player (not again on re-entry), by the usual
rules. Players inside are invisible (armour and held items included) to everyone outside that smoke, but can still be hit;
players in the same smoke see each other normally (per-viewer invisibility via a small packet rewrite); players inside cannot see anyone outside the smoke at all (hidden for them, so they cannot hit them either); name tags and
health bars are hidden across the smoke's edge. Spectators are not affected: they see everyone, only the name tags of
players inside a smoke are hidden from them. Sounds: `tactical:throwable.smoke_start` / `smoke_loop` (every 4 s) / `smoke_end` (mono). Item model
`tactical:timed_smoke`. Examples: `items/smoke_potions.yml`.

## Effects
Every effect has a `type`. Available now:

| Type | Keys |
|---|---|
| `potion` | `effect` (any vanilla effect id), `level` (1 = I), `duration-ticks`, `polarity` (`positive`/`negative`; defaults to the effect's own: speed positive, slowness negative; neutral effects must say) |
| `cleanse` | `polarity` (default positive). Instantly removes every vanilla and custom effect (and fire / freezing) and breaks any cobweb the target is standing in (map cobwebs come back at the next map reset) |
| `knockback` | `distance` (blocks on flat ground, default 7.5), `lift` (upward speed, default 0.42), `polarity` (default negative). Launches the target backwards, away from where they are looking |
| `flash` | `duration-ticks` (default 60), `polarity` (default negative). The target's screen turns fully white while they can still move; the last second fades out |

Flash is drawn in the world, not on the HUD, so F1 does not remove it: two huge white text-display backgrounds ride
on the target, are visible only to them, always face their camera and render on top of all blocks (in first and third
person). Particles and the first-person hand can still show on top.

Mining fatigue (`type: potion, effect: mining_fatigue`) is changed while a player has it from any source: mining is
disabled completely and the vanilla attack-speed penalty is cancelled out.

Effect sounds: when a player gets an effect they hear its sound (only them; the files are stereo, so no distance
falloff): `tactical:effect.<name>` for blindness, glowing, harming (instant damage), jump_boost, mining_fatigue,
poison, regeneration, speed, weakness (from any source), and cleansing, flashing, knockback (the custom effects).
Re-applying an active effect plays it again. Replace a sound by putting an .ogg at
`resourcepack/assets/tactical/sounds/effect/<name>.ogg` and running `/game pack rebuild`.

Examples: `items/utility.yml` (`cleanse_shot`, `flash_shot`, `knockback_shot`).

New effect types (custom effects) are added in code with `ItemEffects.register("<type>", parser)`; items then use
them in YAML like any other effect. Each effect declares its polarity, which decides who a shot can target.

## Selling custom items
In a kit's shop (`kits/<id>.yml`, see KITS.md): `give: { item: speed_shot }` (instead of `material:`). Purchases are tracked by item id, so
used shots are gone at round end and unused ones are kept like any other purchase.

## Item lore
Every match item gets the same tooltip style: name, a category tag (`UTILITY`, `WEAPON`, `ARMOR`, `ENCHANT`, `AMMO`)
in Pinch on a bordered box, the description, and usage lines ("Right-Click to Use", "Left-Click to Apply to Other
Player"). Weapons and armor from the loadout and the shop get their tag automatically (vanilla attribute lines are
hidden). Arrows stay plain so picked-up arrows still stack. Enchantment upgrades in the shop describe their effect
(e.g. Sharpness I: "+0.5 hearts more damage per hit").

## Weapons (`type: weapon`, `items/weapons.yml`)
A vanilla weapon (`material`: sword, axe, bow, crossbow; enchantments and the single melee / ranged rule follow it)
with its own `model` and stats: `attack-damage` / `attack-speed` (tooltip totals), `arrow-damage-bonus` (extra damage
per arrow, 1 = half a heart), `offhand: false` (F, clicks and drags into the offhand are refused) and `block`
(right-click raises it like a 1.8 sword; while blocking: `melee` / `projectiles` less damage, `knockback` less
knockback). Bundled: Longbow (+0.5 hearts per arrow, main hand only), Compound Crossbow (main hand only, no extra damage;
items schema 6 removes its old bonus), Stone Great Sword (4.5
damage, between the wooden and the stone sword; 1.2 attack speed; blocks 33% melee / 33% arrows / 75% knockback).

## Drinkable potions (`type: potion`)
A real potion in the vanilla bottle (liquid in the effect colour): right-click to drink; its effects are applied when
drunk and no empty bottle is left. Bundled: Potion of Speed, Potion of Jump Boost (30 s).

## Flash
A flash effect in a burst (throwable / timed potion) blinds whoever LOOKS at the burst: within max(16, 3 x radius)
blocks, the burst within 60 degrees of their view and no block in between (other effects of the same item still use
the radius). The flash screen is a bright cream (#fff8e6).

Lingering clouds vary their particle colour a little (like vanilla dust); their particles use unmarked copies of the
dust textures, so the particle shader does not even them out.

## Placed potions: view range
Stationary and detonatable potions are only drawn for players within 15 blocks of them (checked every 4 ticks); the
owner and their teammates always see them, glowing in the team colour.

## Detonatable potions (`type: detonatable_potion`, `items/detonatable_potions.yml`)
Placed like a stationary potion (right-click to throw it, it is placed where it lands; glows for its owner, picked back up with a
left-click before the round, broken by one fully drawn arrow or two critical hits), but it never goes off on its own.

- **Detonating:** the item stays in your hand as the detonator: right-click it again (round live, alive) to set it off.
  It bursts with `radius` (default 5) like the other potions.
- **Charges:** `charges` (default 2). After a detonation the item waits `detonate-cooldown-ticks` (default 600 = 30 s,
  shown as the item's cooldown) before the next one; the last detonation uses the item up. Only one placed at a time.
- **XP bar:** while it is placed, the XP level number shows the charges left and the bar fills up while the item cools
  down (full = ready). A recall countdown takes the bar over while it runs.
- **Recalling:** a detonatable with a `recalling` effect teleports its owner straight to it instead of bursting.
- **Used up:** when the last charge is used, when it is broken, or at the end of the round (a placed detonatable never
  comes back next round).
- Defaults: `harming_detonatable_potion`, `slowness_detonatable_potion`, `recalling_detonatable_potion` (not in any kit
  shop yet: add them with the kit editor or `give: { item: <id> }`).
- Art: inventory icon `detonatable_potion` (+ tinted overlay), tooltip icons, placed model `detonatable_placed` with the
  animated blinker light (liquid tinted with the effect colour).

## Tether, siphon, trail, revive, mimic, mirage (`items/tactical_effects.yml`)
Effect types usable on any shot / potion (`effects: [ { type: ... } ]`):

| Type | Default | What it does |
|---|---|---|
| `tethering` (alias `tether`) | negative, 60 ticks, `radius: 4` | Dragged towards the centre of the burst for the whole duration (about 4.4 blocks a second, easing off in the last 1.5 blocks); never more than `radius` blocks away (put back on the edge if they get further). The leash is drawn as a dotted line. |
| `siphoning` (alias `siphon`) | negative, 100 ticks | While it lasts, whoever hurts the siphoned player (any of their opponents) heals 25% of the damage that hit dealt (never above max health). No damage of its own. |
| `trailing` | negative, 160 ticks | A particle trail behind them (a point every half block) that stays, visible to everyone, until the effect ends. |
| `revive` | positive, instant, thrown | The burst brings back the nearest dead teammate whose death spot is within the radius: alive where they died, full health, with the utility they died with; their melee / ranged weapon only if it still lies where they died (it is taken back from the ground). Teammates get a chat message. |
| `mimic` | positive, 200 ticks | To opponents they look like one of the opponents' alive players: skin, name tag, glowing in that team's colour, leather armour dyed in it. Only visual (opponents see a mannequin that follows every move; hits on it go to the real player). The first hit from anyone ends it: opponents see the body flinch, then the real player. Teammates see nothing different. |
| `mirage` | positive, instant, `duration-ticks: 150` | A clone (mannequin with their skin, armour, held items and name tag) sprint-jumps the way they look for up to 7.5 s; the first hit of anything bursts it into a flash that blinds opponents within 4 blocks or looking at it. |

Defaults: `tethering_throwable_potion`, `siphoning_throwable_potion`, `trailing_throwable_potion`,
`revive_throwable_potion`, `mimic_shot`, `mirage_shot` (not in any kit shop yet).
A revived player's purchases are theirs again (the shop's record of them is set aside on death and restored on revive), so what they still have at round end carries over like any survivor's, including weapons they pick up.

## Stationary potions are thrown (items schema 20/21)
Right-click a stationary or detonatable potion to throw it like a splash potion. It is placed where it comes down; if it
hits a wall, a ceiling or a player, it drops onto the ground below, up to 8 blocks. With no ground (or if placing is no
longer allowed when it lands) it is given back. A detonatable stays in the hand as its detonator, and only one can be in
the air at a time.

## Regeneration (`type: regeneration`)
`{ type: regeneration, hearts: 1.333, duration-ticks: 80 }` heals exactly `hearts` hearts, spread evenly over the
duration, with pink swirls. Unlike vanilla Regeneration it stacks. The Pulse kit's pulsing potion pulses 3 times, 1 s
apart (items schema 22), with 1.33 hearts each, so standing in all 3 pulses heals 4 hearts. Healing yourself with your own utility gives a
quarter, as before.

## Pocket wall
5 wide x 4 tall (it was 3x3), 2 blocks ahead. It snaps to 8 directions (`diagonal: true`) and fills air only. Its blocks
take 25% longer to mine than other construction blocks.

## Cleansing and invisibility
A cleansing burst (`type: cleanse`, positive) cleanses the thrower and teammates in its radius as before. It also strips
every opponent in the radius of every positive effect: beneficial potion effects (bought absorption hearts stay),
recalling and mimic.
