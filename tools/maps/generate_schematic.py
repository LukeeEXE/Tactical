#!/usr/bin/env python3
"""
Generates a WorldEdit (Sponge v2) schematic of a 3-lane bomb map, plus a top-down preview PNG and the setup
commands. Usage: python3 generate_schematic.py <out-dir>

Layout (north = -Z at the top of the preview): defenders spawn north-centre, attackers south-centre, site A west,
site B east. Lanes: A long (west), mid (centre corridor with a courtyard) and B long (east); A short / B short link
the courtyard to the sites; the defenders have rotation corridors behind both sites. Floor at y 0, walls up to y 6.
"""
import gzip, io, json, os, struct, sys

W, L, H = 64, 72, 8          # x, z, y
DATA_VERSION = 5023          # Minecraft 26.3

# ---------------------------------------------------------------- regions (x1, z1, x2, z2 inclusive)
REGIONS = {
    "def_spawn":   [(26, 2, 37, 9)],
    "atk_spawn":   [(24, 62, 39, 69)],
    "site_a":      [(4, 10, 19, 23)],
    "site_b":      [(44, 10, 59, 23)],
    "lane": [
        (12, 4, 26, 7), (37, 4, 52, 7),          # defender rotations to A / B
        (12, 8, 16, 9), (47, 8, 51, 9),           # ... and down into the sites
        (28, 10, 35, 61),                         # mid corridor
        (24, 30, 39, 40),                         # mid courtyard
        (8, 63, 24, 67), (39, 63, 55, 67),        # attacker exits to A / B long
        (6, 24, 11, 66), (52, 24, 57, 66),        # A long / B long
        (18, 32, 27, 36), (36, 32, 45, 36),       # A short / B short (from the courtyard)
        (16, 24, 20, 36), (43, 24, 47, 36),       # links into the sites
    ],
}
FLOOR = {"def_spawn": "minecraft:smooth_quartz", "atk_spawn": "minecraft:smooth_quartz",
         "site_a": "minecraft:polished_deepslate", "site_b": "minecraft:polished_deepslate",
         "lane": "minecraft:polished_andesite"}
WALL_DEFAULT = "minecraft:light_gray_wool"      # coloured bricks in the pack
WALL_NEAR = {"site_a": "minecraft:orange_wool", "site_b": "minecraft:light_blue_wool",
             "def_spawn": "minecraft:blue_wool", "atk_spawn": "minecraft:red_wool"}
WALL_TOP = "minecraft:stone_brick_slab[type=bottom,waterlogged=false]"
WALL_HEIGHT = 5                                  # wall blocks at y 1..5, slab trim at y 6
COVER = "minecraft:barrel[facing=up,open=false]"
COVER_TALL = "minecraft:spruce_planks"
GLASS = "minecraft:glass"

# cover: (x1, z1, x2, z2, height, block)
COVERS = [
    # site A
    (8, 13, 9, 14, 2, COVER), (14, 18, 15, 18, 1, COVER), (6, 20, 6, 21, 2, COVER_TALL), (17, 12, 17, 13, 2, COVER),
    # site B
    (54, 13, 55, 14, 2, COVER), (48, 18, 49, 18, 1, COVER), (57, 20, 57, 21, 2, COVER_TALL), (46, 12, 46, 13, 2, COVER),
    # mid courtyard
    (31, 34, 32, 35, 2, COVER_TALL), (26, 38, 26, 38, 1, COVER), (37, 31, 37, 31, 1, COVER),
    # A long / B long
    (9, 45, 9, 46, 1, COVER), (54, 50, 54, 51, 1, COVER),
    # defender rotations
    (20, 5, 20, 5, 1, COVER), (44, 6, 44, 6, 1, COVER),
]
# spawn glass (x1, z1, x2, z2): full height planes across every exit
BARRIERS = {
    "atk_west": (24, 63, 24, 67), "atk_east": (39, 63, 39, 67), "atk_mid": (28, 62, 35, 62),
    "def_west": (26, 4, 26, 7), "def_east": (37, 4, 37, 7), "def_mid": (28, 9, 35, 9),
}

# ---------------------------------------------------------------- build the grid
area = {}  # (x, z) -> region name
for name, rects in REGIONS.items():
    for (x1, z1, x2, z2) in rects:
        for x in range(x1, x2 + 1):
            for z in range(z1, z2 + 1):
                if name != "lane" or (x, z) not in area:  # sites / spawns win over lanes
                    area[(x, z)] = name

blocks = {}  # (x, y, z) -> state
def put(x, y, z, b):
    if 0 <= x < W and 0 <= y < H and 0 <= z < L:
        blocks[(x, y, z)] = b

for (x, z), name in area.items():
    put(x, 0, z, FLOOR[name])
for x in range(W):
    for z in range(L):
        if (x, z) in area:
            continue
        near = [area.get((x + dx, z + dz)) for dx in (-1, 0, 1) for dz in (-1, 0, 1)]
        near = [n for n in near if n]
        if not near:
            continue
        wall = WALL_DEFAULT
        for k in ("site_a", "site_b", "def_spawn", "atk_spawn"):
            if k in near:
                wall = WALL_NEAR[k]
                break
        put(x, 0, z, "minecraft:stone_bricks")
        for y in range(1, WALL_HEIGHT + 1):
            put(x, y, z, wall)
        put(x, WALL_HEIGHT + 1, z, WALL_TOP)
for (x1, z1, x2, z2, h, b) in COVERS:
    for x in range(x1, x2 + 1):
        for z in range(z1, z2 + 1):
            for y in range(1, h + 1):
                put(x, y, z, b)
for (x1, z1, x2, z2) in BARRIERS.values():
    for x in range(x1, x2 + 1):
        for z in range(z1, z2 + 1):
            for y in range(1, WALL_HEIGHT + 1):
                put(x, y, z, GLASS)

# ---------------------------------------------------------------- NBT (big-endian, gzip)
def nbt_str(s):
    b = s.encode("utf-8")
    return struct.pack(">H", len(b)) + b

def tag(tid, name, payload):
    return bytes([tid]) + nbt_str(name) + payload

def compound(name, children):
    return tag(10, name, b"".join(children) + b"\x00")

def varint(v):
    out = bytearray()
    while True:
        byte = v & 0x7F
        v >>= 7
        if v:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)

palette = {"minecraft:air": 0}
data = bytearray()
for y in range(H):
    for z in range(L):
        for x in range(W):
            b = blocks.get((x, y, z), "minecraft:air")
            if b not in palette:
                palette[b] = len(palette)
            data += varint(palette[b])

root = compound("Schematic", [
    tag(3, "Version", struct.pack(">i", 2)),
    tag(3, "DataVersion", struct.pack(">i", DATA_VERSION)),
    tag(2, "Width", struct.pack(">h", W)),
    tag(2, "Height", struct.pack(">h", H)),
    tag(2, "Length", struct.pack(">h", L)),
    tag(11, "Offset", struct.pack(">i", 3) + struct.pack(">iii", 0, 0, 0)),
    tag(3, "PaletteMax", struct.pack(">i", len(palette))),
    compound("Palette", [tag(3, k, struct.pack(">i", v)) for k, v in palette.items()]),
    tag(7, "BlockData", struct.pack(">i", len(data)) + bytes(data)),
    tag(9, "BlockEntities", bytes([10]) + struct.pack(">i", 0)),
    compound("Metadata", [tag(3, "WEOffsetX", struct.pack(">i", 0)), tag(3, "WEOffsetY", struct.pack(">i", -1)),
                          tag(3, "WEOffsetZ", struct.pack(">i", 0))]),
])

out = sys.argv[1] if len(sys.argv) > 1 else "."
os.makedirs(out, exist_ok=True)
with gzip.open(os.path.join(out, "tactical_crossroads.schem"), "wb") as f:
    f.write(root)

# ---------------------------------------------------------------- preview + setup notes
try:
    from PIL import Image, ImageDraw
    S = 8
    img = Image.new("RGB", (W * S, L * S), (24, 26, 30))
    d = ImageDraw.Draw(img)
    colors = {"def_spawn": (70, 110, 200), "atk_spawn": (200, 70, 70), "site_a": (230, 150, 60), "site_b": (80, 180, 220),
              "lane": (150, 150, 150)}
    for (x, z), name in area.items():
        d.rectangle([x * S, z * S, x * S + S - 1, z * S + S - 1], fill=colors[name])
    for (x, y, z), b in blocks.items():
        if y == 1 and "wool" in b:
            d.rectangle([x * S, z * S, x * S + S - 1, z * S + S - 1], fill=(60, 62, 68))
        if y == 1 and b in (COVER, COVER_TALL):
            d.rectangle([x * S + 1, z * S + 1, x * S + S - 2, z * S + S - 2], fill=(130, 90, 50))
        if y == 1 and b == GLASS:
            d.rectangle([x * S, z * S, x * S + S - 1, z * S + S - 1], fill=(200, 240, 255))
    for label, (x, z) in {"A": (11, 16), "B": (51, 16), "DEF": (30, 5), "ATK": (30, 65), "MID": (30, 34)}.items():
        d.text((x * S, z * S), label, fill=(255, 255, 255))
    img.save(os.path.join(out, "tactical_crossroads_preview.png"))
except ImportError:
    pass

setup = {
    "size": {"x": W, "y": H, "z": L},
    "note": "Coordinates are relative to where you stood when pasting (the paste starts at your feet, +X east, +Z south; the floor is one block below your feet).",
    "attacker_spawns": [[x, 1, 65] for x in (26, 29, 31, 34, 37)],
    "defender_spawns": [[x, 1, 5] for x in (28, 30, 32, 34, 36)],
    "site_A_corners": [[4, 10], [19, 10], [19, 23], [4, 23]],
    "site_B_corners": [[44, 10], [59, 10], [59, 23], [44, 23]],
    "bomb_spawn": [31, 1, 67],
    "barriers": BARRIERS,
    "bounds": [[0, -1, 0], [W - 1, H + 4, L - 1]],
}
with open(os.path.join(out, "tactical_crossroads_setup.json"), "w") as f:
    json.dump(setup, f, indent=2)
print(f"{len(palette)} block states, {len(blocks)} blocks, {W}x{H}x{L}")
