package dev.tactical.paper.item;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffectType;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Per-viewer invisibility for players inside a smoke: vanilla invisibility is one flag for everyone, so instead each
 * viewer's connection gets a small outbound handler that, for the players hidden from that viewer, sets the
 * "invisible" bit in entity-data packets and blanks equipment packets. Players in the same smoke and spectators get the
 * real packets, so they see each other normally. Uses the server's internal (Mojang-named) packet classes by
 * reflection; if those ever change, it logs once and turns itself off (players then simply stay visible).
 */
final class SmokeVeil {

    private static final String HANDLER = "tactical_smoke_veil";
    private static final byte INVISIBLE = 0x20, GLOWING = 0x40;
    /** Mode bits per (target, viewer): drawn invisible (body, armour, held items); drawn without its glow outline. */
    static final int HIDE = 1, NO_GLOW = 2;
    /** With HIDE: blank only the armour, the held items still show (invisibility shot). */
    static final int KEEP_HANDS = 4;
    /** Drawn glowing for this viewer (seeking). */
    static final int GLOW = 8;

    private final Plugin plugin;
    /** Entity id -> viewer -> mode bits. Read on the network threads. */
    private final Map<Integer, Map<UUID, Integer>> modes = new ConcurrentHashMap<>();
    private boolean broken;

    // reflection
    private Class<?> dataPacket, bundlePacket, equipmentPacket;
    private Constructor<?> newDataPacket, newBundle, newEquipment, newDataValue;
    private Method dataId, dataItems, valueId, valueValue, bundleSub, equipId, equipSlots, pairOf, pairFirst, getHandle, send;
    private Field playerConnection, commonConnection, channel;
    private Object byteSerializer, emptyItem;

    SmokeVeil(Plugin plugin) {
        this.plugin = plugin;
        try {
            ClassLoader cl = plugin.getServer().getClass().getClassLoader();
            dataPacket = Class.forName("net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket", true, cl);
            bundlePacket = Class.forName("net.minecraft.network.protocol.game.ClientboundBundlePacket", true, cl);
            equipmentPacket = Class.forName("net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket", true, cl);
            Class<?> dataValue = Class.forName("net.minecraft.network.syncher.SynchedEntityData$DataValue", true, cl);
            Class<?> serializer = Class.forName("net.minecraft.network.syncher.EntityDataSerializer", true, cl);
            Class<?> pair = Class.forName("com.mojang.datafixers.util.Pair", true, cl);
            newDataPacket = dataPacket.getConstructor(int.class, List.class);
            newBundle = bundlePacket.getConstructor(Iterable.class);
            newEquipment = equipmentPacket.getConstructor(int.class, List.class);
            newDataValue = dataValue.getConstructor(int.class, serializer, Object.class);
            dataId = dataPacket.getMethod("id");
            dataItems = dataPacket.getMethod("packedItems");
            valueId = dataValue.getMethod("id");
            valueValue = dataValue.getMethod("value");
            bundleSub = Class.forName("net.minecraft.network.protocol.BundlePacket", true, cl).getMethod("subPackets");
            equipId = equipmentPacket.getMethod("getEntity");
            equipSlots = equipmentPacket.getMethod("getSlots");
            pairOf = pair.getMethod("of", Object.class, Object.class);
            pairFirst = pair.getMethod("getFirst");
            byteSerializer = Class.forName("net.minecraft.network.syncher.EntityDataSerializers", true, cl).getField("BYTE").get(null);
            emptyItem = Class.forName("net.minecraft.world.item.ItemStack", true, cl).getField("EMPTY").get(null);
            Class<?> serverPlayer = Class.forName("net.minecraft.server.level.ServerPlayer", true, cl);
            playerConnection = serverPlayer.getField("connection");
            Class<?> common = Class.forName("net.minecraft.server.network.ServerCommonPacketListenerImpl", true, cl);
            commonConnection = common.getField("connection");
            channel = Class.forName("net.minecraft.network.Connection", true, cl).getField("channel");
            send = common.getMethod("send", Class.forName("net.minecraft.network.protocol.Packet", true, cl));
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    private void fail(Throwable e) {
        if (broken) return;
        broken = true;
        modes.clear();
        plugin.getLogger().log(Level.WARNING, "[smoke] per-viewer invisibility unavailable; smoke will not hide players", e);
    }

    boolean available() {
        return !broken;
    }

    // ------------------------------------------------------------------ connections

    void install(Player p) {
        if (broken) return;
        try {
            Channel ch = channel(p);
            UUID viewer = p.getUniqueId();
            ch.eventLoop().execute(() -> {
                if (ch.pipeline().get(HANDLER) != null || ch.pipeline().get("packet_handler") == null) return;
                ch.pipeline().addBefore("packet_handler", HANDLER, new Handler(viewer));
            });
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    void uninstall(Player p) {
        try {
            Channel ch = channel(p);
            ch.eventLoop().execute(() -> {
                if (ch.pipeline().get(HANDLER) != null) ch.pipeline().remove(HANDLER);
            });
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // the player is gone anyway
        }
    }

    private Channel channel(Player p) throws ReflectiveOperationException {
        if (getHandle == null) getHandle = p.getClass().getMethod("getHandle");
        Object listener = playerConnection.get(getHandle.invoke(p));
        return (Channel) channel.get(commonConnection.get(listener));
    }

    // ------------------------------------------------------------------ state (main thread)

    /**
     * Sets how {@code target} is drawn for each viewer (viewers not in the map: normally); re-sends where it changed,
     * and with {@code resend} also where it did not (a safety net).
     */
    void set(org.bukkit.entity.Entity target, Map<Player, Integer> wanted, boolean resend) {
        if (broken) return;
        int id = target.getEntityId();
        Map<UUID, Integer> was = modes.getOrDefault(id, Map.of());
        Map<UUID, Integer> now = new ConcurrentHashMap<>();
        for (Map.Entry<Player, Integer> e : wanted.entrySet()) if (e.getValue() != 0) now.put(e.getKey().getUniqueId(), e.getValue());
        boolean same = now.equals(was);
        if (!same) {
            if (now.isEmpty()) modes.remove(id);
            else modes.put(id, now);
        }
        for (Map.Entry<Player, Integer> e : wanted.entrySet()) {
            int mode = now.getOrDefault(e.getKey().getUniqueId(), 0);
            int old = was.getOrDefault(e.getKey().getUniqueId(), 0);
            if (mode != old || (resend && mode != 0)) refresh(e.getKey(), target, mode, old);
        }
        for (Map.Entry<UUID, Integer> e : was.entrySet()) {
            if (now.containsKey(e.getKey())) continue;
            Player v = plugin.getServer().getPlayer(e.getKey());
            if (v != null && !wanted.containsKey(v)) refresh(v, target, 0, e.getValue());
        }
    }

    void clear(org.bukkit.entity.Entity target) {
        set(target, Map.of(), false);
    }

    /** Every entity this currently changes for someone. */
    Set<Integer> targets() {
        return modes.keySet();
    }

    /** Forgets everything about a player (as target and as viewer); nothing is re-sent. */
    void forget(Player p) {
        modes.remove(p.getEntityId());
        for (Map<UUID, Integer> m : modes.values()) m.remove(p.getUniqueId());
    }

    void forget(int entityId) {
        modes.remove(entityId);
    }

    /** Sends the target's flags (and, if the hide bit changed, its equipment) as this viewer should see them. */
    private void refresh(Player viewer, org.bukkit.entity.Entity target, int mode, int old) {
        try {
            byte flags = flags(target);
            if ((mode & HIDE) != 0) flags |= INVISIBLE;
            if ((mode & NO_GLOW) != 0) flags &= ~GLOWING;
            if ((mode & GLOW) != 0) flags |= GLOWING;
            Object value = newDataValue.newInstance(0, byteSerializer, flags);
            send.invoke(playerConnection.get(getHandle(viewer)), newDataPacket.newInstance(target.getEntityId(), List.of(value)));
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
            return;
        }
        if (!(target instanceof Player tp) || ((mode ^ old) & (HIDE | KEEP_HANDS)) == 0 && (mode & HIDE) == 0) return;
        boolean keepHands = (mode & KEEP_HANDS) != 0;
        boolean hidden = (mode & HIDE) != 0;
        Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> eq = new java.util.EnumMap<>(org.bukkit.inventory.EquipmentSlot.class);
        for (org.bukkit.inventory.EquipmentSlot s : new org.bukkit.inventory.EquipmentSlot[]{
                org.bukkit.inventory.EquipmentSlot.HEAD, org.bukkit.inventory.EquipmentSlot.CHEST,
                org.bukkit.inventory.EquipmentSlot.LEGS, org.bukkit.inventory.EquipmentSlot.FEET,
                org.bukkit.inventory.EquipmentSlot.HAND, org.bukkit.inventory.EquipmentSlot.OFF_HAND}) {
            boolean hand = s == org.bukkit.inventory.EquipmentSlot.HAND || s == org.bukkit.inventory.EquipmentSlot.OFF_HAND;
            eq.put(s, hidden && !(keepHands && hand) ? org.bukkit.inventory.ItemStack.empty() : tp.getInventory().getItem(s));
        }
        viewer.sendEquipmentChange(tp, eq);
    }

    private Object getHandle(Player p) throws ReflectiveOperationException {
        if (getHandle == null) getHandle = p.getClass().getMethod("getHandle");
        return getHandle.invoke(p);
    }

    /** The entity's shared flags as the server would send them. */
    private static byte flags(org.bukkit.entity.Entity e) {
        int f = 0;
        if (e.getFireTicks() > 0) f |= 0x01;
        if (e.isSneaking()) f |= 0x02;
        if (e instanceof Player p) {
            if (p.isSprinting()) f |= 0x08;
            if (p.isSwimming()) f |= 0x10;
            if (p.isGliding()) f |= 0x80;
        }
        boolean invisible = e instanceof org.bukkit.entity.LivingEntity le
                ? le.isInvisible() || le.hasPotionEffect(PotionEffectType.INVISIBILITY) : false;
        if (invisible) f |= INVISIBLE;
        boolean glowing = e.isGlowing() || e instanceof org.bukkit.entity.LivingEntity le2 && le2.hasPotionEffect(PotionEffectType.GLOWING);
        if (glowing) f |= GLOWING;
        return (byte) f;
    }

    // ------------------------------------------------------------------ network threads

    private final class Handler extends ChannelOutboundHandlerAdapter {
        private final UUID viewer;

        Handler(UUID viewer) {
            this.viewer = viewer;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (TimedEffects.suppressed(viewer) && mutes(msg)) { // suppression: every sound but the ringing (VOICE)
                promise.trySuccess();
                return;
            }
            Object out = msg;
            if (!broken && !modes.isEmpty()) {
                try {
                    out = rewrite(msg, viewer);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    out = msg;
                }
            }
            super.write(ctx, out, promise);
        }
    }

    private Class<?> soundPacket, soundEntityPacket;
    private Method soundSource, soundEntitySource;

    private boolean mutes(Object msg) {
        try {
            if (soundPacket == null) {
                ClassLoader cl = plugin.getServer().getClass().getClassLoader();
                soundPacket = Class.forName("net.minecraft.network.protocol.game.ClientboundSoundPacket", true, cl);
                soundEntityPacket = Class.forName("net.minecraft.network.protocol.game.ClientboundSoundEntityPacket", true, cl);
                soundSource = soundPacket.getMethod("getSource");
                soundEntitySource = soundEntityPacket.getMethod("getSource");
            }
            Object source;
            if (msg.getClass() == soundPacket) source = soundSource.invoke(msg);
            else if (msg.getClass() == soundEntityPacket) source = soundEntitySource.invoke(msg);
            else return false;
            return !"VOICE".equals(String.valueOf(source));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    private int mode(int entity, UUID viewer) {
        Map<UUID, Integer> m = modes.get(entity);
        if (m == null) return 0;
        Integer v = m.get(viewer);
        return v == null ? 0 : v;
    }

    private Object rewrite(Object msg, UUID viewer) throws ReflectiveOperationException {
        Class<?> c = msg.getClass();
        if (c == dataPacket) {
            int id = (int) dataId.invoke(msg);
            int mode = mode(id, viewer);
            if (mode == 0) return msg;
            List<?> items = (List<?>) dataItems.invoke(msg);
            List<Object> out = new ArrayList<>(items.size());
            boolean changed = false;
            for (Object v : items) {
                if ((int) valueId.invoke(v) == 0 && valueValue.invoke(v) instanceof Byte b) {
                    byte nb = b;
                    if ((mode & HIDE) != 0) nb |= INVISIBLE;
                    if ((mode & NO_GLOW) != 0) nb &= ~GLOWING;
                    if ((mode & GLOW) != 0) nb |= GLOWING;
                    if (nb != b) {
                        out.add(newDataValue.newInstance(0, byteSerializer, nb));
                        changed = true;
                        continue;
                    }
                }
                out.add(v);
            }
            return changed ? newDataPacket.newInstance(id, out) : msg;
        }
        if (c == equipmentPacket) {
            int id = (int) equipId.invoke(msg);
            int m = mode(id, viewer);
            if ((m & HIDE) == 0) return msg;
            boolean keepHands = (m & KEEP_HANDS) != 0;
            List<?> slots = (List<?>) equipSlots.invoke(msg);
            List<Object> out = new ArrayList<>(slots.size());
            for (Object pair : slots) {
                Object slot = pairFirst.invoke(pair);
                String n = String.valueOf(slot);
                boolean hand = n.equalsIgnoreCase("MAINHAND") || n.equalsIgnoreCase("OFFHAND");
                out.add(keepHands && hand ? pair : pairOf.invoke(null, slot, emptyItem));
            }
            return newEquipment.newInstance(id, out);
        }
        if (c == bundlePacket) {
            List<Object> out = new ArrayList<>();
            boolean changed = false;
            for (Object sub : (Iterable<?>) bundleSub.invoke(msg)) {
                Object r = rewrite(sub, viewer);
                changed |= r != sub;
                out.add(r);
            }
            return changed ? newBundle.newInstance(out) : msg;
        }
        return msg;
    }
}
