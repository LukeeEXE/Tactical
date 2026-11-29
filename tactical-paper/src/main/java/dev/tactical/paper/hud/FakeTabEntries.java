package dev.tactical.paper.hud;

import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Fake tab list rows (one connection at a time): the client lays them out like player rows (head, row background,
 * columns of 20), so the scoreboard looks the same at every GUI scale. Sent with the server's internal player-info
 * packets by reflection; if those change, it logs once and turns itself off.
 */
final class FakeTabEntries {

    /** One row: its fake id, the skin (texture properties, may be empty), its text and its place (higher = earlier). */
    record Row(UUID id, String profileName, Collection<ProfileProperty> skin, net.kyori.adventure.text.Component text, int order) {
    }

    private final Plugin plugin;
    private boolean broken;
    private Constructor<?> newUpdate, newEntry, newRemove, newProfile, newPropertyMap, newProperty;
    private Method asVanilla, getHandle, send, createMultimap, multimapPut;
    private java.lang.reflect.Field connection;
    private Object gameMode;
    private Class<?> actionClass;

    FakeTabEntries(Plugin plugin) {
        this.plugin = plugin;
        try {
            ClassLoader cl = plugin.getServer().getClass().getClassLoader();
            Class<?> update = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket", true, cl);
            Class<?> entry = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket$Entry", true, cl);
            actionClass = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket$Action", true, cl);
            Class<?> remove = Class.forName("net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket", true, cl);
            Class<?> profile = Class.forName("com.mojang.authlib.GameProfile", true, cl);
            Class<?> propertyMap = Class.forName("com.mojang.authlib.properties.PropertyMap", true, cl);
            Class<?> property = Class.forName("com.mojang.authlib.properties.Property", true, cl);
            Class<?> multimap = Class.forName("com.google.common.collect.Multimap", true, cl);
            Class<?> gameType = Class.forName("net.minecraft.world.level.GameType", true, cl);
            Class<?> vanillaComponent = Class.forName("net.minecraft.network.chat.Component", true, cl);
            Class<?> chatData = Class.forName("net.minecraft.network.chat.RemoteChatSession$Data", true, cl);
            newUpdate = update.getConstructor(EnumSet.class, List.class);
            newEntry = entry.getConstructor(UUID.class, profile, boolean.class, int.class, gameType, vanillaComponent,
                    boolean.class, int.class, chatData);
            newRemove = remove.getConstructor(List.class);
            newProfile = profile.getConstructor(UUID.class, String.class, propertyMap);
            newPropertyMap = propertyMap.getConstructor(multimap);
            newProperty = property.getConstructor(String.class, String.class, String.class);
            Class<?> arrayListMultimap = Class.forName("com.google.common.collect.ArrayListMultimap", true, cl);
            createMultimap = arrayListMultimap.getMethod("create");
            multimapPut = multimap.getMethod("put", Object.class, Object.class);
            gameMode = gameType.getField("SURVIVAL").get(null);
            asVanilla = Class.forName("io.papermc.paper.adventure.PaperAdventure", true, cl)
                    .getMethod("asVanilla", net.kyori.adventure.text.Component.class);
            Class<?> serverPlayer = Class.forName("net.minecraft.server.level.ServerPlayer", true, cl);
            connection = serverPlayer.getField("connection");
            send = Class.forName("net.minecraft.server.network.ServerCommonPacketListenerImpl", true, cl)
                    .getMethod("send", Class.forName("net.minecraft.network.protocol.Packet", true, cl));
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    boolean available() {
        return !broken;
    }

    private void fail(Throwable e) {
        if (broken) return;
        broken = true;
        plugin.getLogger().log(Level.WARNING, "[tab] fake tab rows unavailable; the tab list scoreboard is off", e);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private EnumSet<?> actions(String... names) {
        EnumSet set = EnumSet.noneOf((Class) actionClass);
        for (String n : names) set.add(Enum.valueOf((Class) actionClass, n));
        return set;
    }

    private Object entry(Row r) throws ReflectiveOperationException {
        Object map = createMultimap.invoke(null);
        for (ProfileProperty p : r.skin()) {
            multimapPut.invoke(map, p.getName(), newProperty.newInstance(p.getName(), p.getValue(), p.getSignature()));
        }
        Object profile = newProfile.newInstance(r.id(), r.profileName(), newPropertyMap.newInstance(map));
        return newEntry.newInstance(r.id(), profile, true, 0, gameMode, asVanilla.invoke(null, r.text()), true, r.order(), null);
    }

    /** Adds rows (a new id, or a new skin: remove it first). */
    void add(Player viewer, List<Row> rows) {
        if (broken || rows.isEmpty()) return;
        try {
            List<Object> entries = new ArrayList<>();
            for (Row r : rows) entries.add(entry(r));
            send(viewer, newUpdate.newInstance(actions("ADD_PLAYER", "UPDATE_LISTED", "UPDATE_LATENCY", "UPDATE_GAME_MODE",
                    "UPDATE_DISPLAY_NAME", "UPDATE_HAT", "UPDATE_LIST_ORDER"), entries));
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    /** New texts for rows the client already has. */
    void text(Player viewer, List<Row> rows) {
        if (broken || rows.isEmpty()) return;
        try {
            List<Object> entries = new ArrayList<>();
            for (Row r : rows) entries.add(entry(r));
            send(viewer, newUpdate.newInstance(actions("UPDATE_DISPLAY_NAME"), entries));
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    void remove(Player viewer, List<UUID> ids) {
        if (broken || ids.isEmpty()) return;
        try {
            send(viewer, newRemove.newInstance(List.copyOf(ids)));
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    private void send(Player viewer, Object packet) throws ReflectiveOperationException {
        if (getHandle == null) getHandle = viewer.getClass().getMethod("getHandle");
        send.invoke(connection.get(getHandle.invoke(viewer)), packet);
    }
}
