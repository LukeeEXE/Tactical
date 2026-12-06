# Implementation status

Legend:
- ✅ done and tested
- 🟡 partial (what is missing is listed)
- ⬜ not started (planned phase in brackets)

## Phase 1: Core infrastructure

| Area | Status | Notes |
|---|---|---|
| Gradle multi-module build, Java 25, pinned deps | ✅ | `tactical-engine` (pure Java) + `tactical-paper` |
| Service registry (ordered enable / reverse disable, fail-safe startup) | ✅ | |
| Config loading, validation with file:line errors, unknown-key warnings | ✅ | |
| Never overwriting admin files; previous version kept on invalid reload | ✅ | Verified on a live server |
| Config schema versioning and migration chain (with backup) | ✅ | No migrations exist yet (everything is v1). Migrated files lose YAML comments; documented. |
| Match-specific config snapshots | ✅ | Immutable records captured at match creation |
| SQLite storage, single writer thread, WAL, versioned SQL migrations, checksum guard, pre-migration backup | ✅ | |
| MySQL / MariaDB | ⬜ | Config rejects anything other than `sqlite` with a clear error |
| Player records and name history (offline lookup), sessions with context | ✅ | `SessionContext` drives the future chat, tab and HUD routing |
| Teams: original identity A/B and current side | ✅ | Identity never changes; sides swap at halftime |
| Match state machine with a legal-transition table | ✅ | Every state can reach CLOSED (tested) |
| Round management: buy → live → planted → end, precedence rules | ✅ | Unit-tested; the real bomb arrived in Phase 2 |
| Halftime, sudden death (4-4 / 8-8), match end, postgame, cleanup | ✅ | Full Quickplay and Competitive flows tested |
| Kit selection ×3 (start, halftime, sudden death 1st/2nd-half kit), no teammate duplicates, deadlock-proof locking, auto-fill | ✅ | Logic and console only; the GUI comes in Phase 4 |
| Pause / resume with countdown; timers, bomb and kit timers frozen | 🟡 | Engine freeze done and tested live. **Missing (Phase 6):** freezing player movement and projectiles, and restoring them |
| Match isolation (cross-match / lobby damage and interaction blocked, friendly fire off) | ✅ | Basic listener; map geometry and items come later |
| Multiple simultaneous matches | ✅ | Tested 2 concurrently on a live server |
| Disconnect → eliminated; reconnect within window → dead until next round | ✅ | Engine plus listener. Voice regroup and spectator come in Phase 4 |
| JSONL match recording: header, footer, unique ids, async writer, fsync of critical events, never overwrite | ✅ | |
| Error isolation: a failing match aborts alone, ERROR event with stack trace, ids in console logs | ✅ | |
| Audit log of admin actions (DB + console) | ✅ | |
| `/game` commands: match test/list/info/end, round end, pause, resume, reload, logs recent/info/errors, debug | ✅ | Permission nodes checked server-side |
| `/game admin add/remove` roles | ⬜ | Phase 6. Phase 1 uses permission nodes (default: op) |
| Restart recovery (checkpoints) | ⬜ | Phase 6. Phase 1 ends running matches as INTERRUPTED on shutdown, with a complete recording |

### Tests
- **Engine unit tests (~335):**
  - full Quickplay and Competitive matches
  - all round-end precedence cases
  - defuse on the detonation tick, plant on the expiry tick
  - pause and multiple pauses
  - disconnect and reconnect
  - halftime skip rules
  - sudden-death kit options
  - a 300-run kit-deadlock fuzz test
  - config errors with line numbers, duplicate keys, the migration chain
  - recording completeness and uniqueness, and refusal to overwrite
- **Live Paper 26.3 (build 259) test with virtual players:**
  - two simultaneous matches
  - full test-mode match to sudden death (4-5)
  - plant, pause during the bomb (timer frozen at 43 s), all attackers dead while planted (round continued), defuse
  - admin end; invalid reload (rejected with line numbers)
  - shutdown mid-match (INTERRUPTED, complete footer)
  - restart (no defaults overwritten, migration not re-run, ids continued)

## Feasibility checks for later phases (server side, verified against the 26.3 jars)
| Feature | Result |
|---|---|
| Mannequin NPC entity with a settable `ResolvableProfile` (skin) | ✅ API present |
| `PlayerInputEvent` (real sneak/movement input, for defuse) | ✅ |
| Data components: `ITEM_MODEL`, `CUSTOM_MODEL_DATA` (strings/floats/flags/colors), `CONSUMABLE`, `BLOCKS_ATTACKS`, `PROFILE` | ✅ |
| Inline object text components: `PlayerHeadObjectContents`, `SpriteObjectContents` (Adventure 5.2) | ✅ API present |
| Per-viewer entity visibility (`setVisibleByDefault`, `showEntity`) | ✅ |
| Cancellable `PlayerStopSpectatingEntityEvent` | ✅ |
| Simple Voice Chat 2.6.27: `Group.Builder#setHidden/setType/setPassword/setPersistent`, `VoicechatConnection#setGroup` | ✅ |
| PacketEvents 2.14.0 wrappers: `EntityMetadata` (per-viewer glow), `PlayerInfoUpdate` (fake tab entries) | ✅ |

### Still needs a real 26.3 client (cannot be tested in this environment)
- Whether left/right clicks arrive while spectating a teammate. The fallback plan is in the architecture doc.
- Rendering of heads and sprites inline in the bossbar, tablist and action bar, and font offsets at GUI scales 1–4.
- The exact item-model JSON for `custom_model_data` strings on the 26.3 client.

These will be tested on your client when the HUD and resource pack are built.

## Phase 2: Maps and core gameplay

| Area | Status | Notes |
|---|---|---|
| Map definitions (YAML, schema v1), versioning, atomic saves and backups | ✅ | Hand edits trigger a DRAFT re-validation |
| In-game editor: create, edit, leave, wand selection, particle preview, bounds, spawns, sites, barriers, construction zones, kits, modes, rename, delete | ✅ | Commands; the editor GUI comes with the GUI framework (Phase 4) |
| Validation: structural + world checks (spawns not in blocks, standable sites, barrier contents, reset round-trip) | ✅ | "Accessible" = has a standable spot. Path-finding from spawn is not done. |
| Validate/publish snapshots (matches never use the live template) | ✅ | |
| Per-match world instances (copy snapshot → load → delete), stale cleanup on startup | ✅ | 56–74 ms per instance for a small map |
| Map pools: create, delete, rename, add, remove, toggle, enable, disable, per-pool reasons | ✅ | Voting and matchmaking use them in Phase 4 |
| Glass and barrier removal at buy-phase end, restore every round (block journal) | ✅ | Live-tested |
| Generic "round-start block changes" beyond barriers | ⬜ | Barriers cover spawn walls; other scripted changes are not implemented |
| Spawns per side, adventure mode, placeholder loadout | 🟡 | The loadout is a config placeholder until kits (Phase 3) |
| Death → instant spectator of alive teammate (no death screen or drops), no enemy spectating, no spectator teleports | 🟡 | Implemented; **needs a client test**. Cycling inputs are logged; final controls in Phase 4 |
| Boundaries and void elimination | ✅ | Every 10 ticks; not client-tested |
| Bomb: carrier assignment, drop/pickup, plant (hold use in site, server-side ground check), planted display without collision, defuse ring, beeps, detonation | 🟡 | Implemented and compiled; **needs a client test** (no player can join from this environment) |
| Defuse: sneak + stationary (server positions), radius, checkpoint owned by the bomb, interruption reasons recorded | ✅ | Logic unit-tested; Bukkit side needs a client test |
| Halftime, sudden death, match completion on maps | ✅ | Full matches on a map instance live-tested |
| Hunger hidden (permanent Hunger effect + transparent sprites), food locked, simulated regeneration | 🟡 | Implemented; visual result needs a client test |
| Locator bar disabled in match worlds | ✅ | It would reveal player directions |
| Lobby spawn (`/game lobby setspawn`), return to lobby after matches, rescue from deleted instances | ✅ | |
| Position snapshots (`SNAPSHOT_POSITIONS`), `DAMAGE`, `PLAYER_KILL`, bomb events, `BLOCK_CHANGE` | ✅ | |
| Resource pack builder: vanilla overrides, overrides folder, double slab + glazed terracotta blocks, validation, deterministic zip | ✅ | Unit-tested and live-built |
| Pack hosting (built-in HTTP), auto-send on join and rebuild, pack format detected from the server | ✅ | HTTP tested with curl; client download untested |
| Construction block = retextured infested stone (pack model override + placeholder texture), silverfish spawns cancelled server-wide | 🟡 | Texture and no-silverfish done; silverfish block live-tested with a TNT control run. The item, placement and breaking come in Phase 3 |
| `/game blocks list` and `give` (exact-state placement) | 🟡 | Implemented; the palette GUI comes in Phase 4 |
| Test matches with real players and a map | 🟡 | Implemented; only virtual players tested |

### Phase 2 live tests (Paper 26.3 build 259, console only)
- The pack was built and served over HTTP (bad paths return 404), and its blockstates were inspected.
- Map validated and published, and the snapshot taken. Validation failures were reported, including a spawn inside a block.
- A full test-mode match on a map instance reached sudden death (4-5):
  - barriers removed 21 + 21 blocks;
  - the glass-only filter skipped a wooden plank;
  - each round reset restored 42 blocks;
  - the instance was deleted at cleanup.
- A Quickplay and a Competitive match ran **on the same map at the same time**, in separate instances.
- Two bugs were found and fixed:
  - copied worlds kept Paper's world UUID metadata, so Paper refused to load them;
  - a match that failed during loading never reached cleanup.

See `docs/PLAYTEST-PHASE2.md` for the client checklist.

## Phase 3: menus, kit selection, economy, shop

| Area | Status | Notes |
|---|---|---|
| Own GUI framework: cancel-first click handling (shift-click, number keys, off-hand swap, double-click collect, drag, hopper moves all blocked), permission re-check on click, rate limiting, live refresh, clean close/disconnect | ✅ | Pulled forward from Phase 4. Not client-tested yet |
| Icon registry: every menu item is a placeholder carrying `custom_model_data` strings (`tactical:icon/<key>`, `tactical:kit/<id>` + `state:<state>`, `tactical:shop/<entry>`), materials in `gui/icons.yml` | ✅ | |
| Kit selection menu (start, halftime, sudden death): opens automatically, live teammate and enemy picks, kit states (available, selected, locked, taken, unavailable), lock button, skip vote, reopen item | 🟡 | Implemented; **needs a client test** |
| Economy engine: start money, cap, win/loss payouts with loss streak (win lowers it by one), kill, assist, plant, defuse, reduced payout for saving attackers, halftime reset, sudden-death floor | ✅ | Unit-tested; payouts verified in a live virtual match |
| Assists (damage in the last 10 s by a teammate of the killer) | ✅ | |
| Shops: every kit has its own shop (`kits/<id>.yml`): categories, item and enchantment entries, price, max carry, enabled flag | 🟡 | **Needs a client test**. Per-map shops / price overrides were scrapped |
| Shop menu: buy, sell back (same round), money display, reasons for refusals | 🟡 | Implemented; **needs a client test** |
| Purchase ledger: retention (round N → usable through N+2), used items disappear, death loses all purchases, halftime clears, all-or-nothing purchase with refund | ✅ | |
| Temporary money display on the action bar during the buy phase | 🟡 | Replaced by the custom HUD in Phase 5 |
| Kits with base kits and custom items (potions, throwables, smoke, TNT, cobwebs, construction blocks, weapons) | 🟡 | Done to the kit design; **needs a client test**. Kit abilities were scrapped |
| Kit editor and shop price editor menus (`/game kits`) | 🟡 | Enabled, category, base kit from your hotbar; price / max buys / enabled per shop entry; Save writes `kits/<id>.yml` (comments kept) and reloads. **Needs a client test** |
| Construction zones | ➖ | Scrapped: construction blocks, cobwebs and TNT can be placed anywhere |
| Bomb sites as drawn outlines (any shape, no height limit) with glowing edge displays | 🟡 | **Needs a client test** (see MAPS.md) |
| Match tab list | Header scoreboard: two team columns (yours left): team score, side and money, then per player head (skull when dead), name (grey when dead), kills, deaths, assists, money (opponents' money frozen during the buy phase); footer `<mode>  Round <n>  [W] [L] ... [/] [/]` (your team's rounds, then the rounds still needed before a team can win); vanilla rows unlisted for match players and restored after | 🟡 **Needs a client test** (alignment) |
| Spectator panel, mouse icons, lore colours | Dead players watching a teammate get a panel left of the hotbar on the action bar: dark box, the teammate's head and name, then [left][right] SWITCH PLAYER (left / right-click cycles); new left / right-click icons from the supplied art (chat, lore and the panel); lore description is vanilla green, usage lines vanilla yellow | 🟡 **Needs a client test** (panel position) |
| Kit utility tooltips, weapon damage lines | Kit menu tooltips list starting and buyable utility with 8 px item icons (tinted potion overlays, hotbar-style amounts, xN buys); weapons show \"Left-Click to Deal N [heart]\" / \"Right-Click to Shoot N [heart]\"; kit icons with a model use paper (no weapon / food tooltip) | 🟡 **Needs a client test** |
| Tab list polish | Rows on light stripes; team header = banner + team name + legend (K / D / A icons, \"$\"); player rows show only numbers centred under the icons, money white and right-aligned; light grey dots; footer in Pinch without the shield: mode, light grey round, [W]/[L], [/]; site glow texture rotated 180; kit tooltip state line one row lower | 🟡 **Needs a client test** |
| Tab list on fake rows | The match scoreboard is 40 fake tab rows (2 columns of 20, server-internal player-info packets by reflection): your team left, opponents right, real heads for players (skull + grey name when dead), native row backgrounds at every GUI scale; ping bars hidden by the pack; header and empty rows use `hud/tab.yml` `blank-skin: {value, signature}` if set (else a default skin); potion lore overlay without shadow; site glow turned 180 degrees on the floor | 🟡 **Needs a client test** |
| Item tooltips, team leather, shorter tab | Tooltips (tag, description, usage) for the bomb (OBJECTIVE), cobwebs, TNT, construction blocks, golden apples, vanilla potions / splash potions and pickaxes (TOOL); everyone wears leather leggings and boots in their team colour (replaced by armour pickups or bought armour); tab columns only as tall as the bigger team (11 rows minimum, so the client keeps two columns) | 🟡 **Needs a client test** |
| Invisibility, drink potions | Invisibility shot (4 s) also hides armour and held items from opponents (per viewer, as in smoke); Speed / Jump Boost potions last 45 s and can only be drunk in a live round; items schema 8 updates existing files | 🟡 **Needs a client test** |
| Big feedback batch | New ROUND_STARTING phase (10 s, shop closed, barriers up) with a Starting in / > 3 < countdown (red, yellow, green); bomb plant must start on a site; golden apples without particles; iron pickaxe Eff II (base-kit items can have enchantments, kits schema 8); heal throwables 0.5x on the thrower, 1.5x on teammates; rejoining after the match ended -> lobby; descriptions light red (harmful) / light green (helpful), damage + heart in #962424, white values / usage text; weapon damage in the description (bow 0.5 - 4 hearts); great sword attack speed; equal-width [W] [L] [/]; chat: bracket colours, no (90s), player icon for kit messages, kit names in capitals with their tooltip, no side line, no score, lime win / red loss, aqua live, assist message, +$ reward, grey death brackets (messages schema 2); kit menu hides opponents' picks until everyone locked, then 5 s reveal; no skip button, centred lock button | 🟡 **Needs a client test** |

### Playtest feedback round 1 (fixed)
| # | Report | Fix |
|---|---|---|
| 1 | No proper game ending | VICTORY/DEFEAT title, chat results (per team K/D/A, damage, provisional MVP), countdown back to the lobby |
| 2 | No bossbar | Boss bar for each team: score, alive heads (a skull for the dead), alive count, phase timer (BUY / live / BOMB / HALFTIME / SUDDEN DEATH / PAUSED); the bar shows remaining time. The custom-font HUD comes in Phase 5 |
| 3 | Bought arrows don't stack | Purchases are plain items that stack. The ledger counts materials (minus the loadout) instead of tagging items |
| 4 | Armor invisible after winning a round | Equipment is re-sent to every viewer 2 ticks after the round-start refill |
| 5 | Protection lost on death, couldn't buy it again | Enchantments are limited by the item, not by past purchases. Dying loses them; new armor can be enchanted again |
| 6 | Durability loss | Match items are unbreakable, and durability damage is cancelled in matches |
| 7 | Couldn't drop the bomb | Drop now runs after the cancelled vanilla drop. The bomb is thrown 1.5 blocks forward, and the dropper can't pick it back up for 2 s |
| 8 | Shop opening | During the buy phase each buyer has an invisible Interaction hitbox around their body that only they can see. Any right-click (empty hand, any item, into the air) targets it and opens the shop. It is hidden while either hand holds an item whose right-click does something itself: blocks, bows/crossbows/tridents, throwables and potions, food and drink, shields and blocking weapons, armor and heads, spawn eggs, buckets and other usable items, plus anything the custom item framework registers. F also opens the shop |
| 9 | Shooting before the round | Bow and crossbow shots and all thrown projectiles are blocked outside live rounds. Drawing and charging still work |
| 10 | Arrows blocked by teammates | Projectiles pass through teammates and dead players |
| 11 | Team names | Messages and HUD say Attackers/Defenders, coloured by team identity (red = started attacking, blue = started defending) |
| 12 | Space after the head | Tab-list names in matches get a space after the head and the team colour |

### Playtest feedback round 3
| Report | Change |
|---|---|
| F (swap hands) opened the shop | Removed: F swaps hands normally before the round, so bows and items can go in the off hand |
| Arrows passing through teammates made enemy hits feel odd | Off by default (vanilla: arrows stop on teammates and deal no damage). Optional: `matches.projectiles-pass-through-teammates: true` |
| Shop box too small | 2.5 × 4.0 blocks, centred on the eyes (configurable: `matches.shop-hitbox`) |
| Heads in the kit menu not the real player | Heads use the login skin. If the login profile has none (offline mode, or a proxy not forwarding skins), the skin is looked up from Mojang by UUID, then by name, in the background. `/game debug heads` shows where each online player's skin came from |
| Add the Pinch font with vertical offsets | TTF fonts in `resourcepack/fonts/` generate `tactical:<name>` plus `_down_<n>` / `_up_<n>` variants; Pinch is shipped with attribution |

### HUD redesign (playtest round 4)
| Request | Change |
|---|---|
| Pinch only in the boss bar | Pinch is not the default font; only the boss bar text and scores use it (`hud.yml → bossbar.font`) |
| Boss bar without role names | Boss bar: score, a translucent team-coloured tile per player with their head (skull on a dark tile when dead), timer panel, enemy tiles, enemy score. Teams stay red/blue by identity |
| Money like the gem counter | Action-bar money widget on the hunger-bar row: dark rounded panel, coin, right-aligned amount, positioned with horizontal (Negative Space Font) and vertical (shifted font) offsets. A central action-bar owner keeps status messages (plant/defuse progress, shop errors) from erasing it |
| Timer like the round-start timer | `ROUND 4 STARTS IN: 00:10` in Pinch, white label and yellow time, on a dark panel sized to the text; the boss bar is a thin yellow progress line underneath |
| Chat like the reference | `[icon] message` with original icons (kill, round, win/loss, bomb, defuse, timer, warning, coin, kit, info). Players appear as team icon + head + name in the team colour. No crown or rank icons. Adds a kill feed and plant/defuse/disconnect messages; all texts in `messages/en_US.yml` (`chat.*`) |

All positions are estimates and need a client check; every value is adjustable in `hud/hud.yml`.

### HUD round 5
| Request | Change |
|---|---|
| Results like the reference, each team separately, no score | Red separators, a centred "<team> won the match!" line, then one block per team: rank, head, name, dotted leader, and right-aligned columns for kills, deaths, assists, K/D and damage. Each column has a **placeholder icon** (`stat_kills`, `stat_deaths`, `stat_assists`, `stat_kdr`, `stat_damage`); replace the PNGs in `resourcepack/assets/tactical/textures/hud/`. MVP gets a star |
| Score next to the timer | Boss bar row: tiles, score, timer panel, score, tiles (your team on the left) |
| Text not centred on its background | The panel row is laid out symmetrically (fixed-width tile groups and score cells), so the panel is centred on the screen. The timer text is drawn on a second, invisible boss bar and moved up one row (`hud.yml → bossbar.row-spacing`), so the client centres it exactly too, independent of font measurement |
| Square corners | All panels and tiles have square corners |
| Round breakdown | After the winner line, one row per team: `[team icon]` (the provided 16x16 icon, tinted red/blue) then a W/L box per round (placeholders `round_win.png` / `round_loss.png`) with dividers at halftime and before sudden death |
| Team icon everywhere | The 16x16 grey team icon, tinted red/blue, replaces every team shield: kill feed, player names, team names, winner line, team headers and round history |

### HUD round 6
| Request | Change |
|---|---|
| Remove text shadows (NoShadow shader) | That shader no longer works on 1.21.4+, so the built-in `shadow_color` text property is used instead: every boss bar, action bar and HUD background is sent with no shadow. No shader needed |
| Dead players can't reopen the kit menu | When a kit selection opens (start, halftime, sudden death), everyone is teleported to their spawn, alive. Right-click (the same invisible hitbox as the shop) opens the kit menu; the nether-star item is gone |
| Money offset moves with other action-bar text | Every action-bar part (money, hint box, status messages) now has zero width, so each one is positioned independently of the others |
| Map pickup items | `/game map pickup add <item> [amount]`, `removenearest`, `clear`; green particles in the editor. They respawn every round, never despawn or merge, and only alive players can pick them up. Verified on the test server (golden apple spawned at round start) |
| Boss bar width changes / heads move | Every section has a fixed width: the timer panel is sized for the longest possible label (`bossbar.timer-width`), score boxes for two digits, strips for a full team |
| One rectangle behind the heads, bigger score with a background | One translucent team-coloured strip per team; scores use a double-size Pinch font in a dark box |
| Action-bar hint box | Dark two-line box: orange "Right-click to select a kit" / white "No kit selected" (or "Selected: X" / "Locked: X"), and "Right-click to open the shop" / "Buy phase ends in m:ss" in the buy phase. Status messages (plant/defuse progress) replace the second line |
| Remove kill/round reasons | "(fell out of bounds)", "(bomb defused)" etc. are gone from chat |
| Breakdown lines | Light gray instead of red |

### Round 7
| Request | Change |
|---|---|
| Team colours | Red `#b03232`, blue `#204eab` everywhere (boss bar strips, scores, names, chat, results) |
| Kill messages show the method | `chat.kill.<method>`: melee "was slain by", bow "was shot by", trident "was impaled by", other projectiles "was hit by", TNT/explosions "was blown up by", fire, magic, fall, void, thorns. TNT now credits the player who lit it (and teammates' TNT no longer hurts you; your own still does). Custom utility names its own method with `KillMethods.tag(entity, "flashbang", owner)` or `KillMethods.pending(victim, "flashbang", attacker)` and gets a `chat.kill.flashbang` message; unknown methods fall back to `chat.kill`. Deaths without a killer can get `chat.died.<method>` lines (default: "was eliminated.") |

### Round 8
| Report | Change |
|---|---|
| Head backgrounds not one piece | Every background (team strip, timer panel, score boxes, hint box) was 1-8 translucent power-of-two pieces side by side; they are now ONE glyph of the exact width (the pack has every width 1-256 px per background), so there are no seams |
| Action bar width moves | The hint box has a fixed width (`hud.yml → actionbar.hint-width`, default 160) and only grows if a text does not fit |
| Shadows on the boss bar | Verified the server sends `shadow_color: 0` (`/game debug json`) and that the 26.3 client multiplies the shadow alpha by it (no shadow drawn). Still to be confirmed in game |
| Supplied position_tex_color shader | Ported to the 26.3 shader interface (its uniform block layout was from an older version) and shipped in the pack. Note: in 26.3 GUI text and its shadows use the `text` shader, not `position_tex_color`, so this shader only affects GUI sprites containing its two marker colours |

### Round 9
| Request | Change |
|---|---|
| Smoother Glowing shader | The 26.3 variant (post_effect/entity_outline.json + shaders/post/entityglow.fsh) is in the pack; compiles against the 26.3 interface |
| Bow pre-round eats arrows | The cancelled shot no longer uses the arrow (thrown items likewise), and the client's inventory is resynced |
| Timer bar as font icons | The supplied `time/0..10.png` segments (10x1, yellow #FFFF00 on 50 % black) form the bar under the timer panel; the boss bar sprite itself is invisible. Only these icons were taken from the supplied font file |
| Backgrounds centred, +1 px, rounded | Everything is laid out around the player heads (rows 0-7, they cannot be moved): strip 2 px around the heads, timer panel 4 px around the text, square 18 px score boxes; corner pixels removed from every background |
| Timer panel without dead space | The panel fits the text; the space reserved for it stays fixed, so heads and scores do not move |
| Scores | White, double-size Pinch, centred in square boxes |
| Strip centred on the heads | Sized to the team's actual players, placed against the centre |
| Hint box over the item name | Moved up (rows -9..11, clear of the held item's name at row 13); both lines in Pinch |
| Money | Panel 46 px (ends with the hunger bar), amount in Pinch, right-aligned |
| Team colours | Red #d73b3b, blue #2d63d9 |
| Round breakdown | `[W]` light green / `[L]` light red in Pinch |
| Bomb planted message | The planting team sees the site; everyone else only "The bomb has been planted!" |
| Bomb glow | Dropped and planted bomb glow only for the attacking team (defenders see a plain bomb) |
| Bomb planted on the boss bar | No "BOMB PLANTED:" text (only the red time); a third boss bar shows a large bomb icon that flashes with every beep |
| Team icon | The supplied team_flag.png, tinted per team |
| Old hud.yml | Layout keys changed meaning: an older `hud/hud.yml` is backed up and replaced with the new defaults automatically |
| Pack no longer loads after adding the glow shader | The supplied entityglow.fsh initialised globals from uniforms, which strict GLSL compilers (AMD, Intel, macOS) reject, and Minecraft then drops the whole pack. Rewritten to standard GLSL 3.30 (same look). `config.yml → resource-pack.smooth-glow: false` leaves it out if needed |
| Pack still failed (client log) | Cause was the ported position_tex_color.vsh: 26.3 compiles shaders with Vulkan rules, where `gl_VertexID` is `gl_VertexIndex`. Fixed; all bundled shaders now checked with `glslangValidator -V` (Vulkan mode), which reproduces the client's error |

### Round 10
| Request | Change |
|---|---|
| Boss bar at the top of the screen | Content is on the first boss bar again. The game draws inline heads 2 px from the top (rows -1..6, measured from the screenshot), so the strip and boxes start at row -2 (1 px from the edge) to keep 1 px around the heads |
| Timer text behind its background | The text bar is now drawn after the panel bar (moved up instead of down) |
| Heads centred / strip aligned with the score boxes | Strip 1 px around the heads; strip, score boxes and timer panel share the same top; skulls drawn on the same rows as heads; test-player dots centred in the head cell |
| Big gap | Shorter timer labels shrink the reserved timer space; section gap 4 px |
| Timer line sticks out / must match the text | The line is two exact-width pieces (filled #FFFF00, empty 50 % black) exactly as wide as the text |
| Panel width twitching between 00:11 and 00:12 | Widths are measured with every digit at its widest |
| "ROUND 4 STARTS IN:" | Now "STARTING IN:" |
| Planting visual | No text; a bar of the supplied empty/half/full 2x7 icons (20 segments, fills pixel by pixel) on a dark box; defusing uses the same bar |
| Dust particles | The two supplied shapes replace the dust particle (large while young, small when fading) |
| hud.yml | Schema 3: older files are backed up and replaced automatically |

### Round 11
| Request | Change |
|---|---|
| Boss bar bomb icon | Supplied 16x16 C4 icon (drawn at 32 px) |
| Breakdown icons | Kills = sword, deaths = skull, assists = supplied icon; K/D line icon white |
| Announcement icons | Every match announcement (and the round reward / return-to-lobby lines) uses the supplied warning icon; kill and death lines use the skull |
| Boss bar skulls | Supplied skull, centred in the 8 px head cell like a head |
| Plant bar not centred | Simulated against the built pack: horizontally exact (box -24..24, bar -20..20, net advance 0); it sat 1 px low and is now vertically centred too (rows 1..7 in the rows -2..10 box) |

### Round 12
| Request | Change |
|---|---|
| Pointed team backgrounds | Each team strip has its outer end cut at 45 degrees to a point (top row longest); the end next to the score box stays square with rounded corners |
| New team icon | Supplied 14x14 shield, tinted per team |
| Chat icons too big | Large chat icons are drawn 7 px tall (chat capital height), cropped to their ink; each still advances 9 px so the results columns stay aligned |
| Team chat and game chat | Planned for Phase 4 together with voice chat (roadmap updated) |

### Round 13
| Request | Change |
|---|---|
| Gap between the team icon and "]" | Large chat icons are now exactly 7 px wide with the usual 1 px letter gap (verified against the built pack); results layout uses each icon's real width, computed from its pixels |
| Swap assist and bomb icons | Swapped |
| Warning icon in the message colour | Tinted with the first colour the message template gives its own text (player/team placeholders do not count); round reward gold, lobby countdown gray |
| Timer line too short | Now exactly as wide as the timer panel |

### Custom items: Shots (Phase 3)
| Item | Status | Notes |
|---|---|---|
| Custom item framework: `items/*.yml`, item id in persistent data, `/game item list/give`, reload target `items` | 🟡 | Works on the server (items load, shop references validated). Tamper-proof (HMAC) ids come with the exploit checklist |
| Effect registry: pluggable effect types, `potion` (any vanilla effect, polarity from its category) | ✅ | Custom effects register a new type |
| Shot (formerly "spark"): right-click self, left-click teammate (positive) / opponent (negative) with no damage, otherwise a normal punch; used up; 1 s shared cooldown; coloured particle ring + trail | 🟡 | **Needs a client test** |
| Shop sells custom items (`give: { item: <id> }`); ledger counts by item id | 🟡 | Needs a client test |
| Item lore: name, category tag box (UTILITY / WEAPON / ARMOR / ENCHANT / AMMO), description with `<duration>`/`<level>`, mouse usage lines; on shots, loadout and shop weapons/armor, and shop icons | 🟡 | Needs a client test. Mouse icons are placeholder art |

### Kit base kits and kit shops (Phase 3)
| Item | Status | Notes |
|---|---|---|
| Base kit per kit (`base-kit:` in kits/<id>.yml), given every round, vanilla or custom items, fixed slots / armor | 🟡 | Live-tested on the server (no errors); **needs a client test** |
| Shop per kit (`shop:` with melee / utility / ranged), same on every map; map shops removed | 🟡 | Needs a client test |
| Old placeholder kit files (schema 1) are backed up and replaced with the new defaults | ✅ | Verified on the test server |
| Custom shop screen: header/body/footer textures + cart icon as title glyphs, "SHOP" in Pinch, money ingot, exit door, items centred per row; "Inventory" label blanked in all 145 languages | 🟡 | Positions verified against the built pack with the layout simulator; **needs a client test** |
| Default kits | 🟡 | Placeholder contents (wooden sword, pickaxe, a shot; same shop for all) until the real kit designs |
| Arrange the hotbar in the shop: hotbar shown in the visible inventory row, reordered by plain clicks/drags, written back on close (also when the buy phase closes the shop); purchases land in that row | 🟡 | Needs a client test |
| Remembered hotbar layout: saved on shop close and at round end (survivors), applied each round start; lost items leave their slot empty; bomb excluded; reset at halftime / sudden death | 🟡 | Match runs without errors on the server; **needs a client test** |
| Slots remember used/lost items: a re-bought item returns to its old hotbar slot (shop row and round start) | 🟡 | Needs a client test |
| Shop screen alignment (from the in-game screenshot, measured per pixel) | 🟡 | Cart icon placed by its ink (flush with the box's top inside edge); "SHOP" 3 px into its bar; frame strips (footer edge colours) fill the 6 px gaps beside the body and the header's rounded bottom corners, so the vanilla chest border no longer shows |
| Shop screen round 2: utility squares 1 px lower in their box, footer recess moved onto inventory row 3 cols 3-5, CONFIRM button item (3 slots wide), coin instead of gold ingot, door removed, vanilla chest background invisible | 🟡 | Needs a client test. Note: every 6-row chest screen now has an invisible vanilla background (also the kit selection menu) |
| Shop screen round 3: green CONFIRM button (reference style), utility box rebuilt from the original art (white rim under the squares restored; squares unchanged, box 1 px taller at the top) | 🟡 | Needs a client test |
| Shop v2: new header/body/footer textures (slots one column left), absorption column (2/4/6 hearts = Absorption I-III, round only), arrows slot, money "$" in Pinch in the header box and on the action bar, supplied confirm button art; coin and door removed; kits schema 3 | 🟡 | Server-tested (kits migrate, pack builds, match runs); **needs a client test**. The supplied hover/disabled button textures are not used: item models cannot react to the mouse |
| Money in the header bar as ONE item: composite item model of up to 8 Pinch characters, each picked from custom_model_data (strings = character, floats = pixel offset), drawn from row 0 column 8 up into the bar; updates live | 🟡 | Layout verified against the built pack for $0 to $999,999 (every character resolves to its model); **needs a client test** |

### Boss bar v3
| Request | Change |
|---|---|
| Heads as big as the score | Not possible: the 26.3 client draws inline player heads at a fixed 8x8 (PlayerGlyphProvider, GlyphInfo.simple(8)). Only a core text-shader override could enlarge them. As agreed, the whole boss bar is now sized to the heads instead (no scale switch) |
| Time only | The box shows just "00:18" (yellow; red while planted / before sudden death) |
| White timer line | 1 px line under the timer box, white, as wide as the box |
| Closer together | 2 px between strip, score and timer; boxes and strip all 10 px tall (rows -2..7) |
| Health lines | 1 px line under every living player's head, 8 px wide = the head: health / max health (absorption ignored), white, red below 5 hearts |
| Head spacing | Inline heads advance 8 px (verified in the client), not 9: heads no longer drift 1 px per player |
| hud.yml | Schema 4: older files are backed up and replaced |
| Timer white; bomb icon 24 px, 4 px under the timer line (on the time's boss bar); plant/defuse progress moved from the action bar to that spot: white Pinch "PLANTING"/"DEFUSING" over a white 40 px bar on a dark box, shown to the team doing it; grey checkpoint marker while defusing | 🟡 | Server-tested (match with a planted bomb, no errors); **needs a client test** |


### Round: shop money box, timer centring, bomb on the ground
| Request | Change | Status |
|---|---|---|
| Confirm button as one item | Flat plane model (the user's 54x18 parent: one 48x48-unit plane, GUI scale 1.333) with the whole button in a 64x64 texture | 🟡 needs a client test |
| Money in the header's right box | Header redrawn: the long bar ends earlier and a separate recessed box (interior x 138..169) replaces the decoration; the money item draws "$1,234" right-aligned in it | 🟡 needs a client test |
| Square score boxes | 10x10, the same height as the strip | 🟡 |
| Timer centred | Text 1 px lower (text/score offset -1); the colon is pinned to the screen centre and the digits are laid out around it, so the time never shifts when digit widths change; the 27 px box is centred on the same pixel | 🟡 |
| Planting bar 4 px lower | PLANTING/DEFUSING widget uses its own glyph set (boss bar font), 4 px lower | 🟡 |
| Hint box | 22 px tall (1 px more under the text), raised 3 px clear of item names | 🟡 |
| Bomb on the ground | Each round the bomb lies at the map's bomb spawn (fallback: first attacker spawn); attackers pick it up by walking over it, it glows only for attackers. `/game map bombspawn set|clear`, orange column in the editor preview, `bomb-spawn` in the map file, shown in `/game map info` | ✅ Server-tested (BOMB_DROP reason=spawn at round start, forced plant OK) |
| Confirm recess aligned with the slots | Footer recess (52x17 interior) and the `|||` decorations moved 6 px down: the interior now starts at the top of slots 30-32 and spans exactly their width; the button art moved with it | 🟡 needs a client test |

### Kit menu textures
| Request | Change | Status |
|---|---|---|
| Kit menu like the shop | Header / body / footer glyphs from the new textures; header bar shows PICK YOUR KIT / HALFTIME KIT / SUDDEN DEATH KIT | 🟡 needs a client test |
| Red / blue boxes | Red team picks in chest row 1; blue team picks in the inventory's top row (the blue box was moved up 3 px so it sits exactly on that row) | 🟡 |
| Categories | Defense, Damage, Support rows with the new icons; `category` in kits/*.yml (vanguard, sentinel, warden = defense; striker, phantom = damage; medic = support) | ✅ loads |
| Lock button | One item (flat plane model, like the shop confirm) stretched to fill the 60x22 recess; LOCK IN / LOCKED textures; clicking hotbar slots 4-6 locks the selected kit | 🟡 |
| Skip | Vote to skip in the square left of the lock button (hotbar slot 2) | 🟡 |
| Inventory | Put aside while the menu is open, given back on close (items received meanwhile are kept) | 🟡 |

### New kit roster
| Request | Change | Status |
|---|---|---|
| Replace all kits | Bruiser, Tactician (Defense), Initiator, Marksman, Recon (Damage), Medic, Specialist (Support) with the new icons as item models; placeholder base kit and shop (copied from the old Medic) | ✅ Server-tested: old files backed up and removed, 7 kits loaded and in the match kit pool |

### Kit menu v2
| Request | Change | Status |
|---|---|---|
| LOCK IN showing on the hotbar | The lock and skip items now sit in the 3rd inventory row (hidden under the footer) and their models are drawn 22 px lower onto the hotbar-row recesses; the hotbar itself stays empty | 🟡 needs a client test |
| New Medic / Specialist / Bruiser logos | Replaced | ✅ |
| Grey kits | Generated grey logo when a teammate locked the kit or it is not available to you | 🟡 |
| Selected glow | Animated light-grey shine baked into a "selected" logo (no purple enchantment glint) | 🟡 |
| Team boxes | A player's slot shows the logo of the kit they selected / locked instead of their head | 🟡 |
| Category tag | DEFENSE (blue) / DAMAGE (red) / SUPPORT (green) tag in the kit tooltip, same style as item tags | 🟡 |
| Skip button | New skip / skip pressed textures | 🟡 |
| Header icon | Player icon in the header box | 🟡 |
| HUD icons | New kills, deaths, assists (match results), bomb timer icon and team banner | 🟡 |
| Player head model | Menu heads use the new display model (face-on, 1.7x) through their own item model `tactical:player_head`; player heads elsewhere keep the vanilla look | 🟡 needs a client test |

### Bomb on the ground, locked kit icons
| Request | Change | Status |
|---|---|---|
| Locked kit icons | A kit locked by a teammate shows its new "locked" art; kits not available to you keep the generated grey | 🟡 needs a client test |
| Bomb lost out of bounds | A bomb that would land out of bounds, over the void or on nothing (carrier fell / died there, or threw it over the edge) is placed where the carrier last stood on solid ground at least 1.5 blocks inside the border (bomb spawn if there is none); recorded as BOMB_DROP reason `<reason>_rescued` | 🟡 logic only, needs a playtest |
| Dropped bomb look | A real dropped item (TNT), frozen in place (no gravity, never despawns, never picked up or merged by the game: attackers pick it up by walking over it as before); glowing copy shown only to the attackers; "Bomb" label above it (text display, billboard centre); crit particles pulse on it every 0.5 s. The same at round start (bomb spawn) | ✅ Server-tested: 2 items + label spawn at the bomb spawn |
| Red glow on the dropped bomb | The glowing copy joins the main-scoreboard team `tactical_bomb_glow` (colour red) | ✅ Server-tested (team has the item) |
| Potion swirl particles | `entity_effect` and `effect` particles use the same dust textures as `dust` (still tinted by the potion colour) | 🟡 needs a client test |

### Custom effects
| Request | Change | Status |
|---|---|---|
| Cleansing | `{ type: cleanse }`: instantly removes every vanilla and custom effect (positive by default) | ✅ loads |
| Knockback | `{ type: knockback, distance: 7.5 }`: launches the target backwards (away from their view direction), ~7.5 blocks on flat ground | 🟡 needs a playtest (distance tuning) |
| Flashing | `{ type: flash, duration-ticks: 60 }`: white screen drawn in the world (billboard see-through text-display backgrounds riding the player, visible only to them), fades over the last second; F1 cannot hide it | 🟡 needs a client test |
| Mining fatigue | While a player has it: mining disabled completely (block break speed 0), attack-speed penalty cancelled | 🟡 needs a client test |
| Examples | items/utility.yml: cleanse_shot, flash_shot, knockback_shot | ✅ loads |
| Cleanse frees from cobwebs | Cleansing breaks every cobweb the target's hitbox touches (through the arena block journal, so map cobwebs return at the map reset) | 🟡 needs a playtest |
| Shot texture | New bottle + liquid textures as item model `tactical:shot` (liquid tinted with the shot colour, like vanilla potions); default for potion shots, `model:` in items/*.yml overrides it | 🟡 needs a client test |
| Bomb drop animation | Q throws the bomb like a vanilla drop (real item with physics, nobody can pick it up mid-air); where it lands it turns into the frozen dropped bomb (exact spot; out-of-bounds / void throws are rescued as before). Label bobs with the same height and speed as a dropped item; no text shadow | 🟡 label verified on the server, throw needs a playtest |
| Pickup labels | Map pickups get the same name label (item name, "x2" for stacks; billboard centre, no shadow) and pulsing crit sparks; the label follows the item and disappears when it is picked up. Bomb label no longer bobs | ✅ Server-tested (label on the golden apple pickup) |

### Forfeit, skip at match start, 90 s kit selection
| Request | Change | Status |
|---|---|---|
| Skip button in the bottom-left slot | The skip vote now also exists in the first kit selection, so the button is always there while picking; every kit selection starts early only when everyone is locked AND both teams voted to skip | 🟡 needs a client test |
| 90 s kit selection and halftime | Defaults kit-select 90, halftime 90; modes/*.yml schema 2 (files still on the old 30 / 60 are moved to 90; customised values stay; the migration rewrites the file without its comments, original backed up) | ✅ Server-tested |
| /forfeit | Team vote: the starter accepts automatically, every other connected teammate gets ACCEPT / REJECT pixel buttons in chat; "A teammate has accepted to forfeit (n/total)" without names; one REJECT cancels; no full yes after 20 s cancels; all yes = the other team wins (end reason FORFEIT). Works in every phase from kit selection to halftime. Admin test: /game debug forfeit <match> | ✅ engine + server-tested forfeit; chat buttons need a client test |
| Forfeit not too early | /forfeit only once half of the first half is played (rounds finished >= ceil(halftime-after-round / 2): 2 with the default 4); before that it tells the player how many rounds are needed | ✅ engine test |
| Glow and sparks from the throw | The thrown bomb is two items on the same path (plain for defenders, red-glowing for attackers) with the crit sparks pulsing from the moment Q is pressed | 🟡 needs a playtest |
| Label in the air | The "Bomb" label follows the thrown bomb (teleported each tick, smoothed) until it lands | 🟡 needs a playtest |
| Effect sounds | 12 sounds in the pack (tactical:effect.<name>); played only to the player who gets the effect: vanilla effects from any source (ADDED / CHANGED, harming for instant damage) and cleanse / flash / knockback | ✅ in the pack; 🟡 playback needs a client test |

### Name tags and health bars
| Request | Change | Status |
|---|---|---|
| No shot trail | Shots only draw the particle ring (`trail:` is ignored) | ✅ |
| Custom name tags | Vanilla name tags hidden (main-scoreboard team `tactical_nametags`, name tags NEVER) for players in a match; instead a text display riding on each living player: name in the team colour, billboard centre, no shadow, faint background like the bomb label; hidden by walls; sneaking hides it; the player never sees their own | 🟡 needs a client test (bots have none) |
| Health bars above players | Second text display above the name: your segments (2 hearts each, borders shared) + the number (6.5; generated 8.5-9.5 and "10" in the same style). Seen by teammates, and by an opponent only after they hurt that player this round | 🟡 needs a client test |
| Boss bar enemy health | The heads row is now one boss bar per player: an opponent's health line only shows once you hurt them this round (teammates always) | 🟡 needs a client test |
| Cross-world teleports | Players carrying name tags / flash screens drop them before being moved to another world (Paper refuses otherwise); same-world teleports carry them along | ✅ checked in Paper's code |
| Timed throwable potion | type: throwable: snowball throw with elytra whoosh, 2 s fuse from the first hit (drops there, small bounce), left-click lights a 5 s fuse that keeps burning after the throw (bursts in the air or in hand), fuse frames F1-F5 (liquid tinted), burst radius 5 with line of sight, effects by polarity, 3 explosion sound variants (yours + pitched down/up), one pling for the thrower on any hit; examples in items/throwables.yml. Fuse sounds are generated placeholders (no fuse files were in the upload) | 🟡 needs a playtest |
| Stereo sounds, TNT fuse | Explosion variants converted to stereo (effect sounds already were); explosion volume 1 (16 blocks). Fuse = vanilla TNT primed sound, repeated every 1.5 s on the potion / the player holding it; generated fuse files removed | 🟡 needs a playtest |
| New sounds | Flight sound (repeated every 0.5 s while it flies, replaces the elytra), fuse 2 s / 5 s (mono, volume 0.3, fade with distance; a primed potion's 5 s fuse stops at the throw and the 2 s fuse plays for its last 2 s), shot use sound (mono) | 🟡 needs a playtest |
| Effect sounds from shots | Shots/throwables now play the effect sound directly (regeneration, speed, ...), besides the listener for other sources (one per tick) | 🟡 |
| Tinted health bars | The bar segments take the colour of the player's latest active potion effect (white without one); the number box sits right against the bar | 🟡 |
| Healing -> regeneration | heal_shot / the healing throwable now give Regeneration III for 5 s (~4 hearts). items/*.yml schema 2: instant_health effects in existing files are migrated (name "Healing" -> "Regeneration"; comments are not kept, original backed up) | ✅ Server-tested migration |
| Throwable potion | New type `throwable_potion`: bursts on impact with any block or player (teammates too), radius 4, new textures; the old type is now `timed_potion` (items schema 3 migrates `type: throwable`); examples in items/throwable_potions.yml | 🟡 needs a playtest |
| Flash in F5 / re-flash | The flash screens are now ~200 x 125 blocks so they cover the view in third person too; a new flash during the fade-out makes the screen fully opaque again | 🟡 needs a client test |
| Mono explosion | Throwable explosion variants back to mono (fade with distance, volume 2 = audible up to 32 blocks) | ✅ files checked |
| No items during kit selection | The placeholder loadout (iron sword, bow, 16 arrows) is gone: players without a kit (kit selection) or with an empty base kit get nothing; `matches.placeholder-loadout` in config.yml is ignored | ✅ |
| Planted bomb height | The 0.6-scale TNT is centred on its display: raised to +0.31 so it stands on the floor | 🟡 needs a client test |
| Bomb beep | The planted-bomb beep is the new sound (`tactical:bomb.beep`, mono, fades with distance) | ✅ in the pack |
| Pings | Back on the drop key (Q, needs an item in hand; Q with the bomb still drops it): your ping.png icon (white, native 26 px) on a text display (billboard, through walls), only for your team; every teammate hears the ping on themselves | 🟡 needs a client test |
| Lit fuse moves with the potion | The 5 s fuse is played as ten 0.5 s pieces on whatever carries the fuse (hand, then the thrown potion, then where it lands); at the throw the current piece stops on the player and restarts on the potion | 🟡 needs a playtest |

### Feedback batch (beep, MVP, flash, throwables, kits, forfeit, bow, armour, weapons)
| Request | Change | Status |
|---|---|---|
| Bomb beep | Volume 0.6 (was 1.5); in the last 5 s it beeps every 3 ticks (~7/s) | 🟡 |
| MVP | Results show the letters "MVP" (gold) instead of the star | 🟡 |
| Flash colour | Cream (#F4EACF) instead of pure white | 🟡 |
| Defuse message | "Defuse interrupted (released sneak)" -> "Defuse interrupted" (+ "checkpoint kept") | ✅ |
| Throwable burst | A short-lived sphere of small dust points at the burst radius (plus a small core) instead of a cloud | 🟡 |
| Kit selection | Ends early as soon as everyone on both teams locked a kit (no vote needed), or when both teams vote to skip | ✅ engine test |
| Forfeit | Each player may start one forfeit vote per half (sudden death counts as its own) | 🟡 |
| Bow before the round | A cancelled pre-round shot gives the arrow back (unless it came back by itself; not for infinity bows) | 🟡 needs a playtest |
| Armour pickups | Map pickups that are armour are worn right away (what was in that slot goes into the inventory) | 🟡 |
| Throwable hits | Direct hit on an opponent: 0.5 hearts (credited to the thrower). Throwable potion bursts on the player it hits; timed potion bounces off players like off walls. Negative bursts also hit the thrower, never teammates | 🟡 |
| One melee / one ranged | Kit shop rules `single-melee` / `single-ranged` (default on): buying a weapon replaces the current one in the same slot (refund if bought this round); kept weapons replace the base kit's at round start | 🟡 needs a playtest |
| Knockback looking down | The push follows the view in 3D: looking ahead pushes back (as before), looking down launches upwards (about as high as the push is long), looking up never pushes into the ground | 🟡 needs a playtest |
| Kit double click | Clicking a selected kit again (or double-clicking) no longer locks it; lock with LOCK IN or right-click | ✅ |
| Health bar tint | Effects from custom items tint the health bar in the item's own `color`; Hunger never tints it | 🟡 |
| Defuse halfway line | The checkpoint line is now darker grey and 1 px taller above and below the bar, so it shows on the filled and empty parts | 🟡 |
| Arrow "phasing" | Not a plugin bug: the hit registers server-side (damage + hurt sound) and the server removes the arrow; the shooter's client keeps drawing it until that removal arrives (ping-dependent, vanilla behaviour) | ℹ️ |
| Absorption on health bars | Gold absorption segments (2 hearts each) come first, then the health segments; the number is built from digit glyphs, so it shows the real total ("13.5") | 🟡 needs a client test |
| Timed lingering potion | `timed_lingering_potion`: timed potion whose burst leaves a 2.5-block cloud for 10 s (vanilla area-effect cloud for the look, in the item colour, spreading out over 0.5 s); effects applied every second to players in it by the usual rules; start / loop / end sounds (mono); examples in items/lingering_potions.yml | 🟡 needs a playtest |
| Lingering potion textures | Own item model `tactical:timed_lingering` (liquid tinted with the item colour, fuse frames F1-F5 like the timed potion); no left-click priming (the fuse starts on the first hit) | 🟡 needs a client test |
| Timed smoke potion | `timed_smoke_potion`: 3-block smoke sphere for 15 s of tinted dust puffs on its surface; effects once per player on entering; name tags hidden across the smoke edge; an outer shell of big puffs (radius + 4.5, shown only to players inside) keeps the F5 view in the smoke (no barrier blocks); your textures and mono sounds; examples in items/smoke_potions.yml | 🟡 needs a playtest |
| Smoke / lingering pling, smoke animation | No pling for the thrower from lingering clouds or smoke. Smoke puffs are animated: a big dust blob that always covers the puff, with smaller dust blobs around its edge growing and shrinking (8 frames), three variants out of step | 🟡 needs a client test |
| Absorption seen by opponents | A hit fully soaked up by absorption now counts as damage, so the opponent sees the health bar (with the gold absorption) | 🟡 |
| Absorption tint | The absorption effect's blue no longer tints the health segments | 🟡 |
| Utilities in the offhand | Shots and throwables work from the offhand: right-click when the main hand holds no custom item, left-click (apply a shot to a player, light a fuse) when the main hand is empty | 🟡 needs a playtest |
| Smoke = one cube | The smoke is one slowly turning cube (animated see-through smoke texture in the item colour, replaceable model); players on different sides of the smoke are hidden from each other entirely, the map stays visible; the outer puff shell is gone | 🟡 needs a playtest |
| Smoke = forced dust, invisible players | The smoke is coloured dust particles (forced to show even with particles turned down, a few hundred at a time); players inside are invisible with armour and held items hidden (still hittable); name tags hidden across the edge; spectators see everyone and are no longer frozen, only name tags of players in smoke are hidden from them; the cube model is gone | 🟡 needs a client test |
| Shared effect colours, hollow smoke | One colour per effect for every item and the health-bar tint (items/*.yml schema 4 drops per-item colours); smoke is a hollow, denser dust shell (even spiral, ~500 dust at once); invisible players in smoke are no longer see-through to teammates (friendly invisibles off on the name-tag team) | 🟡 needs a client test |
| Smoke blinds insiders | Players inside a smoke do not see players outside it (hidden per viewer, back on leaving / smoke end / becoming a spectator); spectators are never hidden or blinded | 🟡 needs a client test |
| Per-viewer smoke invisibility | Invisibility is no longer a potion effect: each viewer's connection rewrites the target's entity flags (invisible bit) and equipment, so players in the same smoke and spectators see each other normally, everyone else sees them invisible; if the server internals change it logs one warning and turns itself off | 🟡 needs a client test |
| Vanilla lingering cloud, absorption right, steady dust | Lingering clouds are plain vanilla area-effect clouds (the plugin only filters who gets what, via the cloud's apply event); absorption segments sit right of the health; particle core shader keeps dust in the shared effect colours close to the exact colour (dust textures marked blue 254) | 🟡 needs a client test |
| Item ids after the textures | `_timed_potion` -> `_timed_throwable_potion`, `_lingering_potion` -> `_lingering_timed_throwable_potion`, `_smoke_potion` -> `_smoking_timed_throwable_potion`, first-version `_throwable` -> `_timed_throwable_potion`; items/*.yml schema 5 renames them, old ids still resolve (kits, items already held); item ids may be up to 64 chars | ✅ |
| Kit design, placeables, TNT | All 7 kits get their designed base kit and utility shop (kits schema 5, items/kit_items.yml, 17 new items); effect colours are the vanilla ones; construction blocks / cobwebs / TNT placeable anywhere in a live round (adventure can-place/can-break data), only placed blocks breakable, all reset each round; placed TNT auto-lit with a red countdown, own-team vs enemy texture per viewer, explosions never break the map; invisible players have no name tag for opponents | 🟡 needs a client test |
| Feedback batch (walls, smoke hits, glow, TNT, weapons) | Bursts hit everyone in the radius through walls; smoke: players on different sides are invisible to each other (per viewer) but can hit each other, glowing players are never hidden; flashed players see no glow outlines; TNT = normal TNT entities (enemy look-alike retextured via tnt[unstable=true]), `tntExplodes` on in match worlds so it deals damage (placer + opponents), never breaks the map; kit right-click no longer locks; golden apples can be eaten; cleansing keeps absorption; buying more absorption refunds the lower tier; Longbow, Compound Crossbow, Stone Great Sword (`type: weapon`) | 🟡 needs a client test |
| Shop progression | Melee: Stone Sword, Stone Great Sword, Wooden Axe, Sharpness I, Knockback II (iron sword / iron axe gone); ranged enchant Punch II; Compound Crossbow no extra damage, $600 (below the Crossbow); Arrows x6; shop rule `bow-and-crossbow` (Marksman: one bow + one crossbow); kits schema 7, items schema 6 | 🟡 needs a client test |
| Great sword nerf, look-flash, requests | Great Sword 4.5 damage and 33% melee block; flash bursts blind whoever looks at them (16+ blocks, 60 degree cone, line of sight); brighter cream flash; lingering cloud colour variation; Speed / Jump Boost potions are drinkable vanilla potions (type potion); right-click in melee/ranged requests the item from teammates (hover shows the tooltip); items schema 7 | 🟡 needs a client test |
| Gifting buy requests | Right-click in melee/ranged: sell back (own purchase this round), else toggle a request; teammates' ACCEPT button buys it for the requester with their money (`/buyrequest`); gifted purchases are never sold back; owned items cannot be requested; requests end on purchase, cancel, death or buy-phase end | 🟡 needs a client test |
| Gift upgrade refund | Upgrading a gifted weapon refunds its price to the teammate who bought it (they get a chat line); gifts lost on death refund nothing | 🟡 needs a client test |

### Money icon, aligned kit items, enchant descriptions, kill feed
| Request | Change | Status |
|---|---|---|
| Money messages | Round reward, requests (and cancels), gifts and upgrade refunds use the new orange warning icon (untinted) | 🟡 needs a client test |
| Kit tooltip alignment | Utility icons are padded to the widest icon's width, so the item names after them line up | 🟡 needs a client test |
| Enchantment books | Shop enchant upgrades describe their effect (Sharpness: +0.5 hearts per hit; Knockback / Punch: about 3 blocks further per level; Power, Quick Charge, Piercing, Multishot, Flame, Fire Aspect, Efficiency, Protection) | 🟡 |
| Kill feed | `/killfeed chat|screen|both` (stored per player, default chat). Screen: top right, one row per elimination on the boss bar lines (first row on the first boss bar), newest at the bottom, gone after 5 s, at most 5 rows. Row = killer head + name + weapon icon on a pointed box in the killer's team colour, then victim head + name on a box in theirs (slanted edges meet). Weapon icon: the bow/crossbow an arrow came from, a thrown item, TNT for explosions, else the held item (utility uses its tooltip icon, weapons their item texture). Deaths without a killer show a skull and the victim. Position / rows / time in `hud/hud.yml` → `killfeed` | 🟡 needs a client test |

### Tab list: skull head, kit icons, no dots
| Request | Change | Status |
|---|---|---|
| Dead players | Their tab head becomes the skull (invisible skin + the skull drawn on the head spot) instead of a skull next to the head; uses the built-in invisible head (overridable in `hud/tab.yml`) | 🟡 needs a client test |
| Kit icon | The player's kit icon (8 px, its item texture) between the head and the name | 🟡 needs a client test |
| Dots | The dotted line between the name and the numbers is gone | ✅ |
| Grey warning icon | Grey (and dark grey) messages use the new grey warning art, untinted | 🟡 needs a client test |

### Kill feed v2, invisibility shot, vanilla harming splash
| Request | Change | Status |
|---|---|---|
| Timer moved on kills | The feed used a translation offset that still advanced by the row's width, which re-centred the top boss bar. The feed now has its own boss bar line (zero advance), so the timer row never moves | 🟡 needs a client test |
| Feed rows closer | Pack text shader (`core/text.vsh`, GUI only): feed rows carry a colour code (red & 15 = 3, green & 15 = 13, blue & 7 = row) and are lifted from the third boss bar line onto the first, 12 px apart (heads and sprites take the text colour, so they move too) | 🟡 needs a client test |
| Feed further right | `killfeed.right` default 430 (was 300; the old offset bug also put it ~50 px further left) | 🟡 |
| Invisibility shot | 3 s; opponents see your held items (armour still hidden); any hit from another player (melee, arrows, throwables) ends it | 🟡 needs a playtest |
| Bruiser harming splash | A vanilla splash potion of Harming I (thrown and applied by the game: up to 3 hearts, less further from the impact; no friendly fire); cannot be thrown before the round is live. Items schema 10 migrates existing files | 🟡 needs a playtest |

### Gameplay batch (pre-phase-change)
| Request | Change | Status |
|---|---|---|
| Opponent kit locks in chat | "X locked kit Y" only goes to the player's own team | ✅ |
| Picked-up utility kept | Items picked up from the ground (map pickups, block drops, arrows) are tracked per round and never count as a kept purchase | 🟡 needs a playtest |
| Throw cooldown | 1 s between two throws of any throwable potion ("orb") | 🟡 |
| Arrows between rounds | Every arrow in the map is removed at round start | ✅ |
| Offhand fall-through | A right-click with anything but a weapon (or an empty hand) in the main hand never uses the offhand item (throwables and shots) | 🟡 needs a playtest |
| Smoke sounds | Start / loop / end at 60 % of their old volume | 🟡 |
| Timed utility in the countdown | Timed potions can be lit (left-click) in the 5 s countdown; throwing still waits for the live round | 🟡 |
| Footsteps | An extra footstep sound (the block's own step, ~3.5x the game's volume) every 1.67 blocks for players on the ground; crouching players get none | 🟡 needs a playtest |
| Teammates in smoke | Teammates (bodies, equipment, name tags) are never hidden by smoke | 🟡 |
| Natural regeneration | Off in match worlds (`naturalHealthRegeneration` false) | ✅ |
| Smoke shape | A full sphere around the burst (at least 1.5 blocks above the floor under it); no puffs inside walls / the floor | 🟡 needs a client test |
| Structure voids | Player-only walls: clients see them as barriers (resent every 2 s), moving into one is undone server-side; utility, arrows and spectators pass | 🟡 needs a playtest |
| Weapon drops | An eliminated player's melee and ranged weapon (whole stack, all components) drop where they died; nobody picks them up by walking over them; a right-click (interaction entity, "[right-click] to pick up" tag) swaps it with your weapon of that kind, which is dropped in its place (or goes into a free slot). Cleared at round start; picked-up weapons are not kept into the next round | 🟡 needs a playtest |
| Potions in the countdown | Drinkable potions work in the 5 s countdown (vanilla splash potions still wait for the live round) | 🟡 |
| Countdown inside the buy phase | The countdown is 5 s and taken out of the configured buy phase: with `buy-phase: 30` the shop is open 25 s, then 5 s countdown | ✅ engine tests |

### Follow-ups: drop label, post-round, carried weapons, smoke floor, cursor items
| Request | Change | Status |
|---|---|---|
| Drop label | The "[right-click] to pick up" tag is hidden by default and shown only to a player whose view passes within 0.5 blocks of the drop, up to 6 blocks away | 🟡 needs a client test |
| After the round | `round-end` is 7 s (modes schema 3 migrates 5 -> 7): players walk around freely; when the next round starts, placed blocks, weapon drops, arrows, lit TNT, clouds, thrown projectiles, falling blocks and loose items are cleared (map pickups and the bomb keep their own handling) | 🟡 |
| Picked-up weapons | Tagged `tactical:picked_up`; a survivor keeps them into the next round (replacing their weapon of that kind), never counted as a purchase, never sold back; lost on death, reset at halftime / sudden death | 🟡 needs a playtest |
| Smoke | Centred on the floor again, the full sphere drawn (puffs inside the floor too) | 🟡 |
| Items on the cursor | The real cause of utility carried into the next round: the item held on the cursor (and the 2x2 crafting grid) is emptied before the inventory reset. The ground-pickup tracking from the last batch is removed | 🟡 needs a playtest |

### New effects
| Effect (`type:`) | Behaviour | Status |
|---|---|---|
| `recalling` (positive, 10 s) | When it ends the player is teleported back to where they got it (if still alive); the XP bar counts down (client-side only, the real XP comes back) | 🟡 needs a playtest |
| `suppression` (negative, 10 s) | Every sound to that player is dropped (network filter) except a quiet 2.6 kHz ringing (`tactical:effect.suppression`, played on the Voice channel) | 🟡 needs a client test |
| `constraining` (negative, 7.5 s) | No utility: custom items, potions, cobwebs, TNT, construction blocks, golden apples ("Your utility is disabled") | 🟡 |
| `vulnerability` (negative, 8 s) | Damage from players to them x1.25 | 🟡 |
| `weakness` (negative, 8 s) | Their damage to players x0.75 and mining speed -75%; replaces Mining Fatigue (items schema 11 migrates `potion: mining_fatigue` effects, the Tactician's throwable becomes "Throwable Potion of Weakness") | 🟡 |
| `seeking` (positive) | Opponents within 15 blocks glow (only for that player) for 1 s, and again 5 s later | 🟡 needs a client test |
| `weaving` (negative, instant) | 2-3 cobwebs in free spots of the 3x3 area at their feet (journaled, gone next round); no vanilla weaving effect | 🟡 |
| Affected count | After a throwable bursts the thrower's action bar shows "<item>: N players affected" | 🟡 |
| Flash (throwables) | Flashes everyone inside the burst sphere, or who sees any part of it (centre + 14 surface points in the 60 degree view cone, in range, line of sight) | 🟡 |
| Flash (shots) | Everyone in the match looking at the user (16 blocks, line of sight) is flashed for the full time; the user one second shorter | 🟡 needs a playtest |

Every new type takes `duration-ticks` (not seeking / weaving) and `polarity`. Ended early by death, cleansing, leaving or the end of the round.

### Effects v2
| Change | Behaviour | Status |
|---|---|---|
| `suppression` | Also Slowness I and Nausea (the screen distortion) for the duration | 🟡 |
| `seeking` removed -> `revealing` | Used by the glowing throwable (items schema 12 migrates negative glowing throwables): opponents within `radius` (15) of the burst with no block between the burst and their eyes or body glow for the thrower's whole team for 1 s, re-checked and shown again 5 s later. On a shot: around the user. Counts towards "N players affected" | 🟡 needs a client test |
| `constraining` | The hotbar cooldown sweep on every utility item for the duration (custom items' cooldown group + cobwebs, TNT, construction blocks, golden apples, potions); cleared if cleansed | 🟡 |
| `levitation` (negative, 2.5 s) | Vanilla Levitation I (~2 blocks up over 2.5 s), no fall damage on the way down | 🟡 |
| `illusion` (negative, 15 s) | Outgoing packets rewritten for that player: health always full (own hearts), item slots that held utility when the buy phase ended show those stacks; health bars over heads and health lines on the boss bar are hidden. Hardcore hearts cannot be switched on mid-game (the client only reads that flag when joining), so the hearts show full instead | 🟡 needs a client test |
| `freezing` (negative, 5 s) | The 3x3 blocks under their feet are shown to them as blue ice (the slipperiest block: the client slides), jump height halved, 0.5 hearts every 2 s (credited to the thrower), frozen hearts and the powdered snow overlay (freeze ticks locked at max) | 🟡 needs a client test |

### Effects v2 follow-up
| Change | Behaviour | Status |
|---|---|---|
| Illusion hearts | A Wither effect is shown to that player only (no damage, no icon); the pack draws every withered heart sprite transparent, so their hearts are invisible (empty outlines). Health is still sent as full (no low-health shaking) | 🟡 needs a client test |
| Freezing | No more fake blue ice: movement speed x0.5 instead (plus half jump height, frozen hearts, snow overlay, 0.5 hearts / 2 s) | 🟡 |
| Suppression | Darkness (the dark pulsing vignette) instead of Nausea | 🟡 |

### Lingering, pulsing, falloff, stationary
| Change | Behaviour | Status |
|---|---|---|
| Lingering potions | No fuse, no priming: they bounce once off the first block / player and burst as soon as they land ("Timed Lingering" renamed "Lingering" by items schema 13). New textures still to come | 🟡 needs a playtest |
| `pulsing_potion` | Bursts on impact like a throwable potion, then again at the same spot: `pulses` (4) bursts every `pulse-ticks` (20) at `intensity` 0.66 of the effect durations. Example in items/pulsing_potions.yml | 🟡 |
| Falloff | Radius bursts (throwable, timed, pulsing, stationary; not lingering / smoke clouds): 100% within 1.5 blocks of the centre, down to 75% at the edge, applied to effect durations (flash time, custom effect time); a flash seen from outside the radius counts as the edge | 🟡 |
| `stationary_potion` | Right-click a block to place it (needs ground). A player it affects (opponents for negative items) within `trigger-radius` 3.5 with nothing solid in between and not crouching sets it off: two bleeps, burst `warning-ticks` (30) later with `radius` 5 (falloff, hit "pling", affected count). Gone at the end of the round. Example in items/stationary_potions.yml | 🟡 needs a playtest |

### New utility textures
| Change | Detail | Status |
|---|---|---|
| Updated textures | Throwable potion, timed potion (+ fuse frames), smoking potion (+ frames), lingering potion (no fuse frames: all frames use the base texture), shot bottle and liquid | 🟡 needs a client test |
| Pulsing potion | Item model `tactical:pulsing_potion` (default for `pulsing_potion`), tooltip icon | 🟡 |
| Stationary potion | Inventory model `tactical:stationary_potion`, tooltip icon; once placed it is the 3D model `tactical:stationary_placed` (supplied Blockbench model, liquid tinted in the item colour), standing on the block at a random rotation | 🟡 needs a client test |
| Lingering tooltip icon | Updated | 🟡 |

### Stationary potion owner glow / pick-up, effect sounds
| Change | Detail | Status |
|---|---|---|
| Stationary placement | Can be placed in the buy phase and the 5 s countdown too; it only arms once the round is live | 🟡 needs a playtest |
| Owner glow | The placed potion glows (team colour) for the player who placed it only | 🟡 needs a client test |
| Pick back up | Left-click (interaction hitbox) by its owner gives it back during the buy phase / countdown; after that: "It cannot be picked up once the round has started" | 🟡 needs a playtest |
| Sounds | New effect sounds: constraining, freezing, illusion, vulnerability, weaving, suppression (start, end, 2 s ring loop replayed while suppressed, all on the Voice channel), the stationary potion's double bleep; the custom Weakness plays the old Mining Fatigue sound | 🟡 needs a client test |

### Balance, daggers, longbow, recall sounds, glow hitboxes
| Change | Detail | Status |
|---|---|---|
| Recalling sounds | Enderman teleport sound where it was triggered, and again (higher) where the player reappears | 🟡 |
| Site glow hitboxes | The glow displays (and placed stationary potions) are flagged invisible: the client skips invisible entities in the F3+B hitbox view, displays still render | 🟡 needs a client test |
| Falloff | Edge of a burst now 66% (was 75%) | 🟡 |
| Ranges | Timed potions +2.5 blocks (5 -> 7.5), smokes +1 (3 -> 4), pulsing potions 1.5; descriptions updated (items schema 14 migrates existing files) | 🟡 |
| Durations | Flash: timed 1.5 s, throwable 2.5 s; freezing 3.5 s; illusion 7.5 s | 🟡 |
| Daggers | `wooden_dagger` (wooden sword damage) and `stone_dagger` (stone sword damage), `critical: false`: falling hits deal normal damage; your textures. Not in any kit shop yet | 🟡 |
| Longbow | Full draw takes 2 s (pull animation stretched to match): a fully drawn shot flies 1.4x faster and deals 7.5 hearts; released earlier it is a vanilla bow (no more +0.5 bonus). `full-charge-ticks/-damage/-speed` | 🟡 needs a playtest |

### Trapdoor retextures
| Change | Detail | Status |
|---|---|---|
| Waxed copper trapdoors | `blocks/*.yml`: `state: "minecraft:waxed_copper_trapdoor"` (or waxed_exposed_ / waxed_weathered_ / waxed_oxidized_) with a `texture:` replaces that trapdoor's look in every facing / half / open state (vanilla trapdoor templates), and its item; the unwaxed trapdoors keep the copper look. Placed like a normal trapdoor (`/game blocks give <id>`) | 🟡 needs a client test |

### New weapon shop and economy
| Change | Detail | Status |
|---|---|---|
| Starting weapons | Wooden Dagger, Bow, 4 arrows in every kit | 🟡 |
| Melee / ranged / absorption | See KITS.md "Shared weapon shop" (kits schema 9 replaces the kit files, old ones backed up) | 🟡 needs a playtest |
| New weapon items | knockback_wooden_sword, punch_bow, light_crossbow (-1 heart per arrow: 3.5 hearts), multishot_crossbow (items schema 15 adds them); weapons can carry `enchantments`; `arrow-damage-bonus` may be negative | 🟡 |
| Utility prices | Scaled so each kit's utility totals 650-850 (rounded to 50) | 🟡 |
| Economy | Unchanged values (800 start, 200 kill, 300 plant for the team, 3000 win, 1900 / 2400 / 2900 loss streak); survivors of a lost round now get a flat 1000 whatever the streak (`survived-loss`, economy schema 2 migrates) | ✅ engine tests |

### Elimination, countdown and round-end sounds and titles
| Change | Detail | Status |
|---|---|---|
| Elimination sounds | The killer hears kill_1..kill_4 for their 1st..4th+ elimination of the round, and the ace sound when they eliminate the whole enemy team alone | 🟡 needs a client test |
| Countdown | 3, 2, 1 play countdown_tick (5 and 4 silent); when the round goes live: "GO!" title (green, bold) + countdown_go | 🟡 |
| Round end | Title "Round Won" (lime) / "Round Lost" (red), subtitle in grey: Bomb Defused / Enemy Defused, Bomb Detonated, Enemy Team Wiped / Team Wiped, Time Ran Out; round_victory / round_loss sound | 🟡 needs a client test |

### Kill feed method icons
| Change | Detail | Status |
|---|---|---|
| Kill method icon | The kill feed shows how the kill happened instead of the weapon: melee (swords, axes, daggers), ranged (bows, crossbows, tridents, projectiles), utility (throwables, potions, TNT, effects, everything else), fall (falls, the void). Deaths without a killer: the fall icon for falls / the void, the skull otherwise | 🟡 needs a client test |

### Post-round pickups, spectator panel, effect items
| Change | Detail | Status |
|---|---|---|
| Post-round pickups | Dropped weapons can be swapped in the 7 s after a round too (and are carried into the next round) | 🟡 |
| Spectator panel | Every part is placed with a net advance of 0 (the old translated offsets still advanced by their content's width, pushing the head, name and hint to the right of the box) | 🟡 needs a client test |
| Kill feed | Rows end 290 px right of the centre (fits GUI scale 3 at 1080p) | 🟡 |
| Stationary potion | Throwdown: drops 0.7 blocks onto the block with a tilt (5-tick interpolation) and a glass tap; during the round one fully drawn / critical arrow or two critical melee hits (anyone) break it without it going off | 🟡 needs a playtest |
| One glowing effect | `glowing`, `seeking`, `revealing` and a potion `effect: glowing` are all the same effect (opponents in range and in sight glow for the user's team, twice) | ✅ |
| Effect items | items/effect_potions.yml: a throwable potion for every negative custom effect (suppression, constraining, vulnerability, weaving, levitation, illusion, freezing; weakness and glowing already exist) and the Shot of Recalling / Shot of Seeking. Not in any kit shop yet | 🟡 |
| Ranges | Throwable potions 4 -> 3 blocks, pulsing 1.5 -> 2.5 (items schema 16 migrates) | 🟡 |

### Glowing and revealing split again
| Effect | Detail | Status |
|---|---|---|
| Glowing | The vanilla Glowing effect as before: the glowing throwable makes opponents in its radius glow through walls for 10 s (glowing sound on them). Items schema 17 turns revealing throwables back into this | 🟡 |
| Revealing | The Shot of Revealing (was Shot of Seeking): opponents within 15 blocks of the user, in sight, glow for the user's team for 1 s and again 5 s later (resonating chime for the user on each pulse). `seeking` stays an alias of `revealing` | 🟡 |

### Buy-request click, halftime cleanup, weakness, sell-back, self-healing
| Change | Detail | Status |
|---|---|---|
| Buy for a teammate | The ACCEPT button is a custom click action (handled by PlayerCustomClickEvent) instead of a run_command click, so the client no longer asks to confirm a command | 🟡 needs a client test |
| Halftime / kit selection | Dropped weapons, arrows, loose items and placed blocks are cleared when kit selection opens (match start, halftime, sudden death) | 🟡 |
| Weakness | A potion `effect: weakness` (vanilla -4 melee damage, which cancelled a dagger hit) is the custom Weakness instead: 25% less damage, 75% slower mining | 🟡 |
| Sell-back | Selling back a weapon you bought this round gives your starting weapon of that kind back (same slot) | 🟡 needs a playtest |
| Self-healing | Regeneration from your own utility on yourself lasts a quarter as long (was half); shots heal in full | 🟡 |

### Absorption carry-over, halftime reset, spectator clicks
| Change | Detail | Status |
|---|---|---|
| Absorption | What is left of a survivor's absorption at round end comes back next round (not refundable, lost on death, reset at halftime); more can be bought on top as long as the bought hearts are more than what is left | 🟡 needs a playtest |
| Halftime / kit selection | Every connected player counts as alive again (tab list and boss bar stop showing last round's deaths) and inventories stay empty while picking kits | 🟡 |
| Spectator switching | Clicks are read from the packets (right-click / use: next teammate, left-click / spectator action / attack: previous); attached to a camera the client sends no normal interact events and a left-click in the air is a "spectator action" packet | 🟡 needs a client test |

### Weapon slots in the saved hotbar, stationary throw
| Change | Detail | Status |
|---|---|---|
| Saved hotbar | Weapons are remembered by kind: one melee slot and one ranged slot (bow / crossbow apart with the bow-and-crossbow rule). Whatever melee weapon you have next round goes into the melee slot (die with a stone sword: the wooden dagger takes its slot), same for ranged | 🟡 needs a playtest |
| Stationary potion placing | Thrown from the player's hand: starts at the hand, arcs up tumbling (4 ticks), lands upright on the block (4 ticks), glass tap; snowball throw sound | 🟡 needs a client test |

### Match chat and team voice
| Change | Detail | Status |
|---|---|---|
| Team chat | In a match, chat goes to your team ("[Team] Name: ..." in the team colour); start the message with `!` or use `/all <message>` to reach everyone in the match ("[All]"). Lobby chat never reaches players in a match and match chat never reaches the lobby; the console sees all of it | 🟡 needs a playtest |
| Team voice | With Simple Voice Chat (bukkit-2.6.27, optional `softdepend`) installed: each team of each match gets a hidden, password-protected ISOLATED group (teammates hear each other anywhere, nobody else hears them); after the match everyone in it shares one group for the results. Players cannot join / leave these groups themselves; reconnects are put back (checked every 2 s and on voice connect); groups are removed at match cleanup | 🟡 needs a test with the voice plugin and mod |

### No proximity voice, potion kill credit
| Change | Detail | Status |
|---|---|---|
| Proximity voice | Off everywhere: microphone audio from a player who is not in one of the match groups is dropped, so the voice mod is only used for team (and end-of-match) voice | 🟡 needs a test with the voice plugin and mod |
| Potion kills | Potion damage carries no attacker, so kills by Harming / Poison / Wither from lingering clouds, bursts, pulses and stationary potions were not credited. Whoever applied the harmful effect is now the attacker for that damage (for as long as the effect lasts, +1 s): kill, money, kill feed (utility icon) | 🟡 needs a playtest |

### Arrows slot, used utility, negative utility, team colours, bomb carrier
| Change | Detail | Status |
|---|---|---|
| Starting arrows | In the last hotbar slot (kits schema 10 migrates in place, keeping edited prices); bought arrows join that stack | 🟡 |
| Used utility | The purchase ledger follows the inventory as soon as something is used (interact, consume, place, shoot, shot on a teammate), not only at round end, so used utility never comes back next round | 🟡 needs a playtest |
| Negative utility | Thrown negative utility passes through players (stops only on blocks) | 🟡 |
| Team scoreboard teams | One scoreboard team per match team: the team's colour (colours glow outlines), no pushing between teammates, no vanilla name tags | 🟡 needs a client test |
| Teammate glow | Teammates always glow for each other (team colour); the Glowing effect on opponents glows in their team colour | 🟡 needs a client test |
| Bomb carrier | A bomb icon above the carrier's name tag, shown to their teammates only | 🟡 needs a client test |
| Bought arrows (follow-up) | Bought items that merge into a stack the player already has (e.g. arrows) stay in that stack wherever the player keeps it; only new stacks are moved into the hotbar row | 🟡 |
| Map blocks | In a match, right-clicking trapdoors, fence gates, containers (barrels, chests, furnaces, hoppers, shulker boxes...) and blocks with a screen (crafting / smithing / enchanting tables, anvils, grindstones, stonecutters, looms, lecterns, ender chests, beacons...) does nothing; held items still work. Creative-mode builders are not affected | 🟡 |

## Phase 4: Multiplayer

### 4.1 Queues and matchmaking
| Change | Detail | Status |
|---|---|---|
| `/play` (alias `/queue`) | No argument opens the Play menu: one button per mode with team size, rounds, players in queue and why a mode is unavailable (e.g. no published map in its pool); click to queue or leave. `/play <mode>` queues, `/play leave` leaves | 🟡 needs a client test |
| Queue | One queue per mode. Only full matches start (two teams of the mode's team size: 5v5). Action bar shows mode, time in queue and players queued. Logging out, joining a match some other way or the mode closing removes the whole group. "Match found" message and sound; if the match cannot start, everyone goes back into the queue with their original time | 🟡 needs 10 players |
| Solver | Groups (parties) stay on one team; among the possible teams the closest average hidden rating is picked; the longest-waiting group is always in; a rating window widens with waiting time (open after 90 s). See ARCHITECTURE §5.4 | ✅ unit + fuzz tests |
| Hidden MMR | Per player per mode (`player_mmr`, DB migration V2), Elo-style with a ±25% performance factor and faster placement (first 10 matches). Updated after real matches that ended normally or by forfeit | ✅ unit tests; 🟡 live update needs a real match |
| Map | Random published, enabled map from the mode's pool (map vote comes in 4.4) | ✅ |

### Voice icon and /ignore
| Change | Detail | Status |
|---|---|---|
| Voice status icon | The resource pack points Simple Voice Chat's own-status HUD sprites (bottom left: microphone, whisper, muted, voice off, disconnected) at a transparent texture through the GUI atlas (the mod's files are left alone and never copied). The icon is drawn by the client mod, so the server cannot switch it per area: it is hidden everywhere, also in matches. There the group HUD (teammates' heads, outlined while talking) still shows who is talking | 🟡 needs a client test with the mod |
| `/ignore <player>` | Works for online players and anyone who has played here. Hides their messages from you (lobby chat, team and all chat, `/msg` `/tell` `/w`; they are told they cannot message you), mutes them in voice chat for you, and blocks their party invites (used by parties, 4.2). They are not told they are ignored. `/ignore` or `/ignore list` shows the list, `/unignore <player>` undoes it. Up to 200; stored in `player_ignores` (DB migration V3) | 🟡 needs two players |

### Friends (4.3), voice icons in the tab list, AFK
| Change | Detail | Status |
|---|---|---|
| Tab list voice icons | Next to each teammate's name (your own team only): Simple Voice Chat's own icons, drawn from the mod's files by a font: microphone off (muted), speaker off (voice turned off), disconnected (not installed or not connected). Only players with the mod see them. "Muted" needs a voice chat version that reports it (2 bytes on `voicechat:client_state`) | 🟡 needs the mod |
| `/friend` (alias `/friends`) | Opens the friends menu. `add <player>` (online players; chat message with ACCEPT / REJECT buttons, 5 minutes to answer; if they already asked you it is accepted), `remove`, `accept`, `deny`, `list`. Max 100 friends. Friends get "X is now online" / "X went offline" notices; on join you see how many friends are online | 🟡 needs two players |
| Friends menu | Your 6-row textures: header with FRIENDS, 8x6 grid of heads, slider (arrows: one row, shift: to the end; track: jump; the thumb moves with the scroll position), footer. Under each head a line: green online, orange AFK, grey offline. Sorted playing, spectating, queueing, online, AFK, offline. Hover: name (with title), level, status (lobby / queueing mode + time / playing mode, map, winning-losing score, round, match time / offline + last seen). Left-click: spectate (friend in a match), right-click: party invite (parties come next; ignored players never get them), shift + right-click: remove | 🟡 needs a client test |
| Spectating | `/spectate <friend>` or left-click in the menu: invisible to the match, first person through the friend (or an alive teammate of theirs when the friend is dead; holds still when none), no free camera, no teleports, action bar with mode, score and time. `/spectate leave`, the match ending or logging out returns you to the lobby | 🟡 needs two players |
| `/block <player>` / `/unblock` | No more friend requests from them (and they are removed from your friends); offers an IGNORE button (same style as ACCEPT) to also `/ignore` them | 🟡 |
| AFK | Not moving / looking around (chat and commands count) for 30 minutes in the lobby, or being taken out of a queue for being AFK (no activity for 5 minutes while queued; the whole group leaves the queue). Cleared by any movement | 🟡 |
| Player titles | `PlayerTitles.setProvider(...)`: a future titles feature plugs in here and the title appears before names in the friends menu and friend messages | ✅ hook only |

### Friends menu full screen, footstep ranges
| Change | Detail | Status |
|---|---|---|
| Friends menu | Back to the original panel size (header, grid panel, footer directly under it): no blank area below. Your own items are still hidden under it (the client is sent empty inventory slots while it is open; the real inventory is untouched and re-sent on close). The panel sits above the screen's centre because the grid has to line up with the chest's slot rows, which Minecraft places in the top part of the screen | 🟡 needs a client test |
| Footsteps | (Reverted) back to the earlier louder footsteps: every 1.67 blocks on the ground, volume 0.55, crouching silent | ✅ |

### Play menu, friends header icon
| Change | Detail | Status |
|---|---|---|
| `/play` (alias `/queue`) | Opens the Play screen from your textures: the right arrow in the header's icon box and "PLAY", the panel with the mode's logo in the big box, arrows either side cycle the modes (tooltips name the previous / next mode), the PLAY button under it (LEAVE while you are queued for that mode, grey when the mode cannot be queued; hovering shows why), plain footer. Your own items are hidden while it is open. `/play <mode>` and `/play leave` still work | 🟡 needs a client test |
| Mode logos | Item `tactical:mode_logo_<mode>` per mode, drawn 1:1 in the big box (up to 88x50 px). Put `logos/<mode>.png` in `plugins/Tactical/resourcepack/` and run `/game pack rebuild` to use your pixel art; until then the mode's name is drawn in pixel capitals | ✅ placeholder |
| Friends menu header | The player icon in the header's icon box. `/friend` and `/friends` open the menu | 🟡 |

### Parties (4.2), lobby hotbar
| Change | Detail | Status |
|---|---|---|
| Lobby hotbar | Slot 1: Play menu, slot 2: friends list, slot 9 (only while queued): leave the queue. Right-click to use; they cannot be moved, dropped or swapped; only in the lobby (not in a match, spectating, or creative / spectator mode) | 🟡 needs a client test |
| `/party` (alias `/p`) | Opens the party menu. `invite <player>`, `accept` / `deny <leader>`, `leave`, `kick <player>`, `disband`, `teleport`. Up to 5 players. Invites: chat message with ACCEPT / REJECT (60 s); invites from players you ignore never arrive (the sender is not told). Leaving or logging out passes the lead to the next member; a party of one ends | 🟡 needs players |
| Party queue | Only the leader can queue (PLAY in the Play menu): the whole online party queues as one group, always on the same team. Any change to the party while queued (join, leave, kick, disband) takes it out of the queue | 🟡 |
| Party menu | Your textures: friends header with the player icon and "PARTY", five player boxes with the leader always in the red one, DISBAND (LEAVE for members) and TELEPORT buttons in the red CONFIRM / PLAY button style (TELEPORT greyed out for members) (the leader asks every member in the lobby to teleport to them; they accept in chat). Hovering a member shows the friends-menu card plus "Party leader / member"; shift + right-click sends a friend request (if not friends and none sent yet); the leader's left-click kicks. An empty box opens the friends list in invite mode (clicking a friend invites them) | 🟡 needs a client test |

### Detonatable potion
| Change | Detail | Status |
|---|---|---|
| Detonatable potion | New utility type: placed like the stationary potion, set off by its owner (right-click the item again), 2 charges, 30 s item cooldown after the first, the last use uses the item up; recalling variant teleports the owner to it; XP bar shows the charges (level number) and the cooldown (bar). Your model, blinker animation, inventory and tooltip icons. See ITEMS.md | 🟡 needs a playtest |
| Placed potions view range | Stationary and detonatable potions are invisible to players more than 15 blocks away (the owner's team always sees them, glowing in the team colour) | 🟡 needs a playtest |
| Burst action bar | After your potion bursts, the action bar line "<potion>: N players affected" also shows the heads of the players it affected (up to 10, then +N) | 🟡 needs a playtest |
| Fast 'test' mode | `modes/test.yml` (kit select 3 s, buy 2 s, round 5 s) is for quick admin checks: `/game match test` now warns when it is used, and it is never offered in the Play menu / `/play`. Use `/game match test quickplay <map> ...` for real timers | ✅ |
| Tab list icons | Voice icons no longer push the stats and money: the icon was counted 9 px narrower than players with the voice mod see it. Name + icons now always end before the first stat column (long names are shortened instead) | 🟡 needs a client test |
| Bomb carrier icon | The boss bar's bomb art (not the small pixel bomb) over the carrier's head for their teammates, and next to their name in their team's tab list column | 🟡 needs a client test |
| Dagger crits | Daggers (`critical: false`) can no longer crit at all: no crit sound, particles or bonus (the attacker's fall distance is cleared just for the hit and given back after, so fall damage is unchanged) | 🟡 needs a playtest |
| Defusing lockdown | While you are the one defusing: you cannot walk or jump (looking around is fine; let go of sneak to stop), attack, use any utility, weapon, food, potion or bow, throw anything or swap to a dropped weapon, and you take no knockback from anything | 🟡 needs a playtest |
| Defuse range | Halved: defuse-radius 3.5 -> 1.75 blocks (modes schema 4 migrates unchanged configs; the particle ring follows) | 🟡 needs a playtest |
| New effects | tethering, siphoning, trailing, revive, mimic, mirage (+ 6 default items in items/tactical_effects.yml). See ITEMS.md | 🟡 needs a playtest with players |
| Mirage 7.5 s, revived purchases | Mirage clone lasts 7.5 s (items schema 18 migrates 80 -> 150). A revived player's purchases are restored (set aside on death), so what they still have at round end, including picked-up weapons, carries over | 🟡 needs a playtest |
| Wool sounds | Every wool sound (break, step, place, hit, fall; carpets too) plays the stone sound instead (the pack's wool blocks are coloured bricks); cobweb effects use the cobweb sounds | 🟡 needs a client test |
| Player collision | Off everywhere: match teams and the lobby (team tactical_lobby) never push each other | ✅ |
| Bomb on construction blocks | Planting on construction blocks breaks every construction block under the planter (all the way down); the bomb drops to the real floor | 🟡 needs a playtest |
| Bomb on slabs / stairs | The planted bomb lies exactly where the planter stood (their feet), and the dropped / spawned bomb on the real top of the block (half slabs, stairs, carpets) instead of the block grid: no more sinking in or floating | 🟡 needs a client test |
| Defuse range | 2.25 blocks (+0.5; modes schema 5 migrates unchanged configs) | 🟡 |
| Placed potions on slabs | Stationary / detonatable potions stand on the real top of the block under them (half slabs, stairs...) | 🟡 needs a client test |
| Offhand bow / crossbow | Using a custom item in the main hand never also uses (fires) a bow or crossbow held in the offhand | 🟡 |
| Positive stationary potions | Set off by a teammate (or their owner) coming close; negative ones by an opponent | 🟡 |
| Kit roster | 12 kits in three groups: Duelist (damage), Strategist (support), Guardian (defense); see KITS.md. New items in items/kit_roster.yml incl. the Pocket Wall | 🟡 needs a playtest |
| Regeneration II pulsing potion | Heals exactly 5 hearts: 5 pulses of 1 heart each (new effect type `heal`, hearts per use; items schema 19 migrates an unchanged item). Teammates in the centre get the full amount, the edge 66%, the thrower a quarter (as for all self-healing utility) | 🟡 needs a playtest |
| Pocket Wall preview | While holding the Pocket Wall, see-through blocks show where the wall will go (light blue = built, red = blocked); only the holder sees them | 🟡 needs a client test |

### Moderation: chat filter, voice transcription, mutes, reports

- **Word filter** (engine `moderation/WordFilter`, unit-tested). It uses the categories `racial`, `homophobic` and `sexist` from `plugins/Tactical/moderation/moderation.yml`. Matching survives accents, leetspeak (`0→o`, `1→i`, `3→e`, `@→a`, `$→s`...), repeated letters (`baaad`), single separators (`b.a.d`) and short suffixes. Whole-word matching avoids false hits inside innocent words.
- **Punishment ladder.** Offenses are counted per channel (chat and voice separately). The first offense gives a warning and a `punishments.first-mute-minutes` mute (15 by default). Any later offense gives a **permanent** mute. The offending chat message is never shown to anyone. Staff are notified, and an `AUTO_MUTE` entry is written to the audit log.
- **Chat.** Mutes block chat, `/msg`, `/tell`, `/w`, `/me`, `/say` and `/tm`. Spam protection allows 5 messages per 5 s and blocks repeating the same message within 15 s (staff bypass it).
- **Voice** (needs Simple Voice Chat plus a Vosk model). While a player speaks in a team voice group, their audio is decoded and transcribed **on this server** (offline speech-to-text, Vosk). Words below `voice.min-confidence` are ignored, and the result goes through the same filter. Neither the audio nor the text is stored; only the matched category is stored. A voice-muted player's microphone packets are dropped, so nobody hears them, and the player sees "You are muted in voice chat". Players get a notice on join that voice chat is moderated.
  - **Setup:** download a model from alphacephei.com/vosk/models (for example `vosk-model-small-en-us-0.15`, about 40 MB). Unzip it so that `plugins/Tactical/moderation/vosk-model/` contains `am/`, `conf/` and so on. Without the model the plugin logs a warning and voice is simply not moderated. The Vosk library is downloaded by the server from Maven Central (`plugin.yml` `libraries:`).
- **Staff commands** (`tactical.moderation`, ops by default):
  - `/mute <player> <15m|1h|1d|perm> [all|chat|voice] [reason]`
  - `/unmute <player> [channel]`
  - `/mutes <player>` (offense and mute history)
- **Reports.** Players use `/report <player> <reason> [details]` with the reasons `cheating`, `afk`, `toxicity`, `griefing`, `harassment`, `inappropriate_name`, `inappropriate_skin` and `other` (configurable). There is a 120 s cooldown per target, you cannot report yourself, and the current match id is recorded. Online staff get a clickable notice, and staff see the open-report count when they join. Staff manage reports with `/reports`, `/reports view <id>` and `/reports close <id> [note]`.
- DB migration `V5__moderation.sql` adds the tables `mutes`, `offenses` and `reports`.
- **Verified on the server:** the migration applies, the filter loads (34 entries in 3 categories), the commands are registered, and `/reports` and `/mute` work from the console.
- **Not tested:** in-game chat blocking and the voice transcription. Voice can't be tested here because there is no Simple Voice Chat client and no model.

### Pocket wall at 45 degrees, separate chat/voice word lists

- **Pocket wall** (`pocket_wall`, new option `diagonal`, default `true`): the wall now snaps to the nearest of 8 look directions instead of 4, so it can stand at 45 degrees. A diagonal wall is a staircase of blocks with one filler block per step on the far side, so there are no corner gaps (a 3-wide wall uses 5 blocks per row). The see-through preview shows the same shape. `diagonal: false` brings back the old 4-direction behaviour.
- **Word lists** moved to `plugins/Tactical/moderation/word-lists.yml`, with a `chat:` and a `voice:` section, each holding categories with an `action` and `entries`:
  - `action: mute` counts as an offense: a warning plus 15 min mute the first time, a permanent mute after that.
  - `action: warn` (chat) means the message is not sent and the player is told to watch their language, but nothing is recorded. For voice it is only the notice.
  - An existing `filter:` section in `moderation.yml` is moved automatically into both sections.
- **`/moderation reload`** (staff) reloads `moderation.yml` and `word-lists.yml` without a restart.
- **Verified on the server:**
  - the old `filter:` section is moved into word-lists.yml and removed from moderation.yml;
  - a fresh install writes both files;
  - an added `warn` category loads;
  - an unknown action logs a warning;
  - reload works;
  - the wall shape was checked for all 8 directions with a simulation.
- **Not tested in a client:** the diagonal wall and its preview in game.

### Feedback batch: gameplay, effects, spectators, bugs

- **Kits (schema 12):**
  - wooden pickaxe without enchantments;
  - Stone Dagger and Wooden Sword prices swapped (800 / 500);
  - Compound Crossbow 2400.
- **Pocket wall:**
  - 5x4;
  - fills air only;
  - its blocks take 25% longer to mine (a block-break-speed modifier while you mine one, tracked per block).
- **Pulse:** the pulsing regeneration potion pulses 3 times, a slow regeneration each, 4 hearts if you stay in all 3 (new `regeneration` effect).
- **Tether:** drags opponents to the centre of the burst for its whole duration (it was a leash where it hit them).
- **Siphon:** whoever hurts a siphoned player heals the damage they deal (no more draining).
- **Mimic:** ends on the first hit. Opponents see the body flinch (red flash, hurt sound) for 4 ticks, then the real player.
- **Damage stats** (end-of-game damage) now include:
  - the killing hit, which was missing before because it is cancelled to make the victim a spectator;
  - TNT;
  - utility damage: freezing, harming pulses, bursts, and anything else with a known attacker.
- **Falls:** no damage below 5 blocks (safe fall distance 5, vanilla 3).
- **Post-round PvP:** players can fight (melee, bows, throwables) in the seconds after a round ends. Kills count and dying still loses purchases; the round outcome is already decided.
- **Bomb:** the explosion kills everyone within 15 blocks, its blast spreading out from the bomb over 2 s (modes schema 6, `detonation-kill-radius: 15`).
- **Purchases** never expire any more (`item-retention-rounds: -1`, economy schema 3). They are lost by dying or at halftime.
- **HUD:** "BUY PHASE" and "ROUND N" (or "SUDDEN DEATH") boxes in the plant widget's style, with a bar of the time left, during the buy phase and the countdown.
- **Spectators** (dead players) see the match as their team does:
  - teammates glow;
  - opponents who are invisible (shot) or behind a smoke edge are hidden from them;
  - a flash on the teammate they watch flashes them too;
  - effects end when a player dies.
- **Bugs fixed:**
  - a picked-up bomb goes into the first free hotbar slot (it no longer pushes out slot 8);
  - picking up a weapon from the ground updates your purchases right away (you can buy or sell again, and the swapped one is not handed back next round);
  - the hotbar layout is also saved when you close your inventory during a round, at the end of the buy phase and before your weapons drop on death;
  - stationary potions are thrown and placed where they land.
- **Defuse stopping at half:** no server-side cause found. A defuse now survives 4-tick hiccups, and an interrupted defuse says why on the action bar ("Defuse interrupted (moved)"...). Please note what it says if it happens again.
- **Verified on the server:**
  - every migration (kits 11→12, items 19→21, modes 5→6, economy 2→3) with the expected values;
  - a full fast test match with no errors.
- **Not tested in a client:** everything visual and every interaction above.

### Follow-up
- Siphon: no red line any more (the healer still gets a heart particle).
- Pulse regeneration potion: pulses 1 s apart (items schema 22, `pulse-ticks` 40 -> 20).
- Cleanse: a cleansing burst also removes invisibility from opponents inside it.
- Verified on the server: the migration sets `pulse-ticks: 20`; the build passes. Not tested in a client.

### Kit roster v13, siphon 25%, cleanse vs opponents
- **Kits:** the new roster from the spreadsheet (see KITS.md), renamed Charger, Initiator, Viper, Radiant, Medic, Warden, Shrouder and Nullifier. Kit ids stay the same. Older kit files are replaced with backups; 10 new items are in `items/kit_utility.yml`.
- **Siphon:** heals 25% of the damage dealt to the siphoned player.
- **Cleanse burst:** strips opponents in it of every positive effect:
  - beneficial potion effects, except bought absorption hearts;
  - recalling and mimic.
- Items schema 23 (texts).
- **Verified on the server:**
  - every kit is replaced and shows the new names and shops;
  - every kit item reference resolves;
  - a test match runs without errors.
- **Not tested in a client.**

### Fix: players could not be killed; kit icons; buy-phase text
- **Kill bug:** saving the hotbar layout crashed on an empty hotbar slot (the item key lookup did `item.getType()` on null). Last batch made that save run on a lethal hit, after the hit was cancelled and before the elimination, so the victim stayed alive at half a heart. Fixed:
  - empty slots are skipped;
  - the key lookup accepts null;
  - the pre-death hook is guarded, so nothing there can block an elimination again.

  The same crash is why hotbars "did not save": the round-end save failed whenever a hotbar slot was empty.
- **Kit icons:** the 12 new kit icons, plus their locked versions, are bundled (`pack/kits/<name>.png`, `locked_<name>.png`). Kits schema 14 points each bundled kit at its icon (`tactical:kit_icon_charger`...); custom kits keep theirs. The grey and selected variants are generated as before.
- **Buy phase / round boxes:** text only (BUY PHASE / ROUND N / SUDDEN DEATH on the dark box), no bar.
- **Verified on the server:**
  - the kit migration 13 -> 14 sets the icons;
  - the pack contains every variant;
  - a test match runs without errors.
- **Not tested:** a kill in a client.

### Profiles, ranks, titles, Discord; moderation v2
- **Moderation:** a chat message with a filtered word is not sent, and the player is told why; there is no offense or mute. Voice chat follows `punishments.ladder` (default `[warn, warn, 6h, 1d, 1w, perm]`):
  - a warning mutes the player in chat and voice until they type `/acknowledge <code>` (6 random letters, kept across relogs; table `warnings`);
  - later offenses mute them for the step's time, the last one permanently.
- **Stationary / detonatable potions** are lobbed at speed 0.6 (was 1.2) and land upright (no flip).
- **Ranks and titles** (`profile/profile.yml`, DB `profiles`, `owned_titles`):
  - **Ranks:** a small icon (`/rank set`, or by permission). The bundled `staff` rank is placeholder art drawn here.
  - **Titles:** collectables. The Beta title (everyone owns it) and the Festive title (`/title give`). An equipped title shows as its small icon in chat and name tags, as its badge on the profile, and colours the name (Beta `#6F80FF`, Festive `#FA6857`).
  - Players switch titles on their profile or with `/title equip`.
- **Chat:** `<rank><title><name>: <message>` in the lobby; `[Team]` / `[All]` + `<rank><title><name>` in matches, where the name keeps its team colour.
- **Lobby name tags:** two lines over the head, like the health bars: rank + title icons + name, and "Level N" under it. They are hidden from yourself and while sneaking, and replace the vanilla tag in the lobby.
- **Profile screen:** opened from the lobby item (slot 3, your head), `/profile [player]`, right-clicking a player in the lobby, or right-clicking a friend. It has:
  - the wide header and the profile card, with the head three slots tall in the 3x3 box;
  - level (a 16x16 number texture inside its slot: one digit 2x, more digits tall and narrow), the ranked slot (empty for now) and status (online / busy);
  - the title badge across three slots;
  - Discord, region (with ping) and playtime;
  - 10 weapon skin slots (dagger, sword and crossbow outlines reused);
  - a footer with invite to party, add friend and trade (trading is not built yet).

  On your own profile:
  - clicking the badge switches title;
  - clicking the region switches region (`/region <id>`);
  - the head and weapon slots say no hats or skins have been released yet.
- **Discord linking** (`/discord link`): Discord's own approval page (OAuth2, scope `identify`), with a small built-in web listener for the redirect. It stays off until `discord.enabled` and an application's client id, secret and redirect URL are set.
- **Verified on the server:**
  - migration V6;
  - profile.yml loads (2 titles, 1 rank, 6 regions);
  - every command is registered;
  - the pack has every profile asset;
  - a layout mock-up built from the pack textures and the menu's slot math puts every icon in its box and the footer buttons on their recesses.
- **Not tested in a client:** everything visual; Discord linking (no application configured).

### Minimap (test)
- **Layouts:** generated per map from its template world.
  - Every block column is scanned for floors a player can stand on (two blocks of headroom; barriers and structure voids count as walls). The floor is flooded from the spawns (steps up of 1 only with room to jump, i.e. 3 open blocks above; drops of up to 4), so only reachable places show.
  - Roofs and ceilings never count as floor: their tops are out of reach. A map without spawns uses only the lowest floor in each column.
  - Tested by building a roofed room, a roofed tunnel and a floating canopy in testarena: the room and tunnel show as floor with walls, and no roof or canopy top shows.
  - Drawn north-up in an outline style: grey floor, light outline along every wall, bomb sites tinted with their letter, on a translucent backdrop, at most 84 px on the longest side.
  - Site letters are in Pinch (`resourcepack/fonts/pinch.ttf`, at its native 7 px, crisp, with a shadow); without that font, the built-in 3x5 letters are used.
  - Files: `resourcepack/minimap/generated/<map>.png` plus `.properties` (origin, scale). Redone when the map's `updatedAt` changes (at startup) or with `/minimap regen [map]`.
  - A hand-drawn `resourcepack/minimap/<map>.png` (north up, covering the map bounds exactly) replaces it.
  - Renderer: engine `minimap/MinimapRenderer` (unit-tested).
- **On screen:** a fourth per-player boss-bar line holds the map glyph plus dots, with no total width. The pack's `text.vsh` recognises the marker colour (red & 15 == 5, green == 0xBB) and moves the glyphs to 44, 6 GUI px from the top-left corner, leaving room left of it for the voice-chat heads.
  - It is drawn in GUI pixels, so it follows the GUI scale.
  - red >> 4 picks the colour (you, team A, team B, bomb, map); blue is the y offset.
  - Position constants: `PackBuilder.MINIMAP_X / MINIMAP_Y`.
- **Shown:** every player is their own small player head, 5 px, on a 7 px plate. The 8 px inline head is shrunk by the text shader (colour index 14 pulls the quad's right and bottom corners in by 3 px; quads are drawn top-left, bottom-left, bottom-right, top-right). Facing is not shown.
  - you: yellow plate, drawn on top;
  - alive teammates: plate in their team colour;
  - opponents, only while revealed (seeking) or glowing: plate in their team colour;
  - your team's Q pings: yellow diamonds, as long as the ping lasts;
  - the planted bomb (everyone) and the dropped bomb (attackers).
- **Verified:**
  - generation on testarena (47x47 px);
  - the 3-lane generator map rendered through the same renderer;
  - the pack has the font, glyphs and shader;
  - `text.vsh` compiles (glslangValidator, GUI and world variants);
  - a test match runs without errors.
- **Not tested in a client:** the on-screen placement and the dots.

### Profile screen alignment, profile item
- **Alignment:** measured from a client screenshot (GUI scale 3), the card was drawn 7 px lower than its slot boxes. The card's top was at GUI y 14 (a glyph with ascent -1 starts at the title baseline, y 13, plus 1).
  - The whole profile frame now sits 7 px higher, using profile-only copies of the wide header and its icon: header ascent 37, icon 31, card 6, footer -104, title text `pinch_up_21`.
  - The friends and party menus are unchanged.
- **Lobby profile item:** a player-card icon (`tactical:lobby_profile`, item id `profile_card`) instead of the player's head. The old head item is replaced automatically.
