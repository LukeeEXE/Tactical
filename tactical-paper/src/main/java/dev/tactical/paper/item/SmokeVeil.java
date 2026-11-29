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
    private static final byte INVISIBLE = 0x20;

    private final Plugin plugin;
    /** Entity id -> viewers it is invisible to. Read on the network threads. */
    private final Map<Integer, Set<UUID>> hiddenFrom = new ConcurrentHashMap<>();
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
        hiddenFrom.clear();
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

    /** Makes {@code target} invisible (body, armour, held items) to exactly {@code viewers}; re-sends where it changed. */
    void set(Player target, Set<Player> viewers) {
        set(target, viewers, false);
    }

    /** {@code resend}: also re-sends the hidden state to viewers that already had it (a safety net). */
    void set(Player target, Set<Player> viewers, boolean resend) {
        if (broken) return;
        int id = target.getEntityId();
        Set<UUID> was = hiddenFrom.getOrDefault(id, Set.of());
        Set<UUID> now = ConcurrentHashMap.newKeySet();
        for (Player v : viewers) now.add(v.getUniqueId());
        if (now.equals(was)) {
            if (resend) for (Player v : viewers) refresh(v, target, true);
            return;
        }
        if (now.isEmpty()) hiddenFrom.remove(id);
        else hiddenFrom.put(id, now);
        for (Player v : viewers) {
            if (resend || !was.contains(v.getUniqueId())) refresh(v, target, true);
        }
        for (UUID u : was) {
            if (now.contains(u)) continue;
            Player v = plugin.getServer().getPlayer(u);
            if (v != null) refresh(v, target, false);
        }
    }

    void clear(Player target) {
        set(target, Set.of());
    }

    /** Forgets everything about a player (as target and as viewer); nothing is re-sent. */
    void forget(Player p) {
        hiddenFrom.remove(p.getEntityId());
        for (Set<UUID> s : hiddenFrom.values()) s.remove(p.getUniqueId());
    }

    /** Sends the target's flags (invisible or real) and equipment (empty or real) to one viewer. */
    private void refresh(Player viewer, Player target, boolean hidden) {
        try {
            byte flags = flags(target);
            if (hidden) flags |= INVISIBLE;
            Object value = newDataValue.newInstance(0, byteSerializer, flags);
            send.invoke(playerConnection.get(getHandle(viewer)), newDataPacket.newInstance(target.getEntityId(), List.of(value)));
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
            return;
        }
        Map<org.bukkit.inventory.EquipmentSlot, org.bukkit.inventory.ItemStack> eq = new java.util.EnumMap<>(org.bukkit.inventory.EquipmentSlot.class);
        for (org.bukkit.inventory.EquipmentSlot s : new org.bukkit.inventory.EquipmentSlot[]{
                org.bukkit.inventory.EquipmentSlot.HEAD, org.bukkit.inventory.EquipmentSlot.CHEST,
                org.bukkit.inventory.EquipmentSlot.LEGS, org.bukkit.inventory.EquipmentSlot.FEET,
                org.bukkit.inventory.EquipmentSlot.HAND, org.bukkit.inventory.EquipmentSlot.OFF_HAND}) {
            eq.put(s, hidden ? org.bukkit.inventory.ItemStack.empty() : target.getInventory().getItem(s));
        }
        viewer.sendEquipmentChange(target, eq);
    }

    private Object getHandle(Player p) throws ReflectiveOperationException {
        if (getHandle == null) getHandle = p.getClass().getMethod("getHandle");
        return getHandle.invoke(p);
    }

    /** The entity's shared flags as the server would send them. */
    private static byte flags(Player p) {
        int f = 0;
        if (p.getFireTicks() > 0) f |= 0x01;
        if (p.isSneaking()) f |= 0x02;
        if (p.isSprinting()) f |= 0x08;
        if (p.isSwimming()) f |= 0x10;
        if (p.isInvisible() || p.hasPotionEffect(PotionEffectType.INVISIBILITY)) f |= INVISIBLE;
        if (p.isGlowing() || p.hasPotionEffect(PotionEffectType.GLOWING)) f |= 0x40;
        if (p.isGliding()) f |= 0x80;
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
            Object out = msg;
            if (!broken && !hiddenFrom.isEmpty()) {
                try {
                    out = rewrite(msg, viewer);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    out = msg;
                }
            }
            super.write(ctx, out, promise);
        }
    }

    private boolean hidden(int entity, UUID viewer) {
        Set<UUID> s = hiddenFrom.get(entity);
        return s != null && s.contains(viewer);
    }

    private Object rewrite(Object msg, UUID viewer) throws ReflectiveOperationException {
        Class<?> c = msg.getClass();
        if (c == dataPacket) {
            int id = (int) dataId.invoke(msg);
            if (!hidden(id, viewer)) return msg;
            List<?> items = (List<?>) dataItems.invoke(msg);
            List<Object> out = new ArrayList<>(items.size());
            boolean changed = false;
            for (Object v : items) {
                if ((int) valueId.invoke(v) == 0 && valueValue.invoke(v) instanceof Byte b && (b & INVISIBLE) == 0) {
                    out.add(newDataValue.newInstance(0, byteSerializer, (byte) (b | INVISIBLE)));
                    changed = true;
                } else {
                    out.add(v);
                }
            }
            return changed ? newDataPacket.newInstance(id, out) : msg;
        }
        if (c == equipmentPacket) {
            int id = (int) equipId.invoke(msg);
            if (!hidden(id, viewer)) return msg;
            List<?> slots = (List<?>) equipSlots.invoke(msg);
            List<Object> out = new ArrayList<>(slots.size());
            for (Object pair : slots) out.add(pairOf.invoke(null, pairFirst.invoke(pair), emptyItem));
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
