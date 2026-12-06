package dev.tactical.paper.profile;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.tactical.paper.core.Service;
import dev.tactical.paper.gui.MenuService;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Opening profiles (the lobby profile item, /profile [player], right-clicking a player in the lobby or a friend in
 * the friends menu) and the profile commands: /title, /rank, /region, /discord, /profileadmin reload.
 */
public final class ProfileUi implements Service, Listener {

    public static final String ADMIN = "tactical.admin";

    private final Plugin plugin;
    private final ProfileService profiles;
    private final MenuService menus;
    private final Predicate<UUID> inLobby;
    private final Function<String, java.util.concurrent.CompletableFuture<java.util.Optional<UUID>>> findByName;
    private final DiscordLink discord;
    private ProfileActions actions;
    private static volatile ProfileUi instance;

    public ProfileUi(Plugin plugin, ProfileService profiles, MenuService menus, Predicate<UUID> inLobby,
                     Function<String, java.util.concurrent.CompletableFuture<java.util.Optional<UUID>>> findByName) {
        this.plugin = plugin;
        this.profiles = profiles;
        this.menus = menus;
        this.inLobby = inLobby;
        this.findByName = findByName;
        this.discord = new DiscordLink(plugin, profiles);
    }

    public void setActions(ProfileActions actions) {
        this.actions = actions;
    }

    /** Opens {@code target}'s profile for {@code viewer} (from anywhere: the lobby item, menus, commands). */
    public static void open(Player viewer, UUID target) {
        ProfileUi ui = instance;
        if (ui != null) ui.openProfile(viewer, target);
    }

    /** Whether this player has a profile open (their inventory is put aside meanwhile). */
    public static boolean viewing(UUID player) {
        return ProfileMenu.OPEN.contains(player);
    }

    @Override
    public void enable() {
        instance = this;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        discord.start();
    }

    @Override
    public void disable() {
        HandlerList.unregisterAll(this);
        discord.stop();
        instance = null;
    }

    public void openProfile(Player viewer, UUID target) {
        if (actions == null) return;
        profiles.profile(target).thenAcceptAsync(pr -> {
            if (!viewer.isOnline()) return;
            Player t = Bukkit.getPlayer(target);
            if (t != null) pr.name = t.getName();
            menus.open(viewer, new ProfileMenu(profiles, actions, pr, viewer.getUniqueId()));
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    /** Right-clicking another player in the lobby opens their profile. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onRightClickPlayer(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !(e.getRightClicked() instanceof Player t)) return;
        Player p = e.getPlayer();
        if (!inLobby.test(p.getUniqueId()) || !inLobby.test(t.getUniqueId()) || t.hasMetadata("NPC")) return;
        e.setCancelled(true);
        openProfile(p, t.getUniqueId());
    }

    // ------------------------------------------------------------------ commands

    private void withPlayer(CommandSender s, String name, java.util.function.Consumer<UUID> then) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            then.accept(online.getUniqueId());
            return;
        }
        findByName.apply(name).thenAcceptAsync(id -> {
            if (id.isEmpty()) s.sendMessage(Component.text("No player called '" + name + "' has played here.", NamedTextColor.RED));
            else then.accept(id.get());
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    private com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> suggest(java.util.function.Supplier<java.util.Collection<String>> values) {
        return (ctx, b) -> {
            for (String v : values.get()) if (v.toLowerCase(Locale.ROOT).startsWith(b.getRemainingLowerCase())) b.suggest(v);
            return b.buildFuture();
        };
    }

    private com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack> onlineNames() {
        return suggest(() -> Bukkit.getOnlinePlayers().stream().map(Player::getName).toList());
    }

    public List<LiteralCommandNode<CommandSourceStack>> commands() {
        LiteralCommandNode<CommandSourceStack> profile = Commands.literal("profile")
                .requires(s -> s.getExecutor() instanceof Player)
                .executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    openProfile(p, p.getUniqueId());
                    return 1;
                })
                .then(Commands.argument("player", StringArgumentType.word()).suggests(onlineNames()).executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    withPlayer(p, StringArgumentType.getString(ctx, "player"), id -> openProfile(p, id));
                    return 1;
                }))
                .build();
        LiteralCommandNode<CommandSourceStack> title = Commands.literal("title")
                .then(Commands.literal("list").requires(s -> s.getExecutor() instanceof Player).executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    var owned = profiles.ownedTitles(p.getUniqueId());
                    p.sendMessage(Component.text("Your titles: " + (owned.isEmpty() ? "none"
                            : String.join(", ", owned.stream().map(ProfileService.Title::id).toList())), NamedTextColor.GRAY));
                    return 1;
                }))
                .then(Commands.literal("equip").requires(s -> s.getExecutor() instanceof Player)
                        .then(Commands.argument("title", StringArgumentType.word())
                                .suggests(suggest(() -> { var l = new java.util.ArrayList<>(profiles.titles().keySet()); l.add("none"); return l; }))
                                .executes(ctx -> {
                                    Player p = (Player) ctx.getSource().getExecutor();
                                    String id = StringArgumentType.getString(ctx, "title");
                                    profiles.equipTitle(p, id.equalsIgnoreCase("none") ? null : id);
                                    return 1;
                                })))
                .then(grantNode("give", true))
                .then(grantNode("take", false))
                .build();
        LiteralCommandNode<CommandSourceStack> rank = Commands.literal("rank")
                .requires(s -> s.getSender().hasPermission(ADMIN))
                .then(Commands.literal("set").then(Commands.argument("player", StringArgumentType.word()).suggests(onlineNames())
                        .then(Commands.argument("rank", StringArgumentType.word())
                                .suggests(suggest(() -> { var l = new java.util.ArrayList<>(profiles.ranks().keySet()); l.add("none"); return l; }))
                                .executes(ctx -> {
                                    CommandSender s = ctx.getSource().getSender();
                                    String r = StringArgumentType.getString(ctx, "rank");
                                    if (!r.equalsIgnoreCase("none") && !profiles.ranks().containsKey(r)) {
                                        s.sendMessage(Component.text("Unknown rank '" + r + "'.", NamedTextColor.RED));
                                        return 0;
                                    }
                                    String name = StringArgumentType.getString(ctx, "player");
                                    withPlayer(s, name, id -> profiles.setRank(id, r.equalsIgnoreCase("none") ? null : r)
                                            .thenRun(() -> s.sendMessage(Component.text(name + "'s rank: " + r, NamedTextColor.GREEN))));
                                    return 1;
                                }))))
                .build();
        LiteralCommandNode<CommandSourceStack> region = Commands.literal("region")
                .requires(s -> s.getExecutor() instanceof Player)
                .then(Commands.argument("region", StringArgumentType.word()).suggests(suggest(() -> profiles.regions().keySet()))
                        .executes(ctx -> {
                            Player p = (Player) ctx.getSource().getExecutor();
                            String r = StringArgumentType.getString(ctx, "region");
                            if (!profiles.regions().containsKey(r)) {
                                p.sendMessage(Component.text("Regions: " + String.join(", ", profiles.regions().keySet()), NamedTextColor.RED));
                                return 0;
                            }
                            profiles.setRegion(p, r);
                            p.sendMessage(Component.text("Region set to " + profiles.regions().get(r).name() + ".", NamedTextColor.GREEN));
                            return 1;
                        }))
                .build();
        LiteralCommandNode<CommandSourceStack> discordCmd = Commands.literal("discord")
                .requires(s -> s.getExecutor() instanceof Player)
                .then(Commands.literal("link").executes(ctx -> {
                    discord.begin((Player) ctx.getSource().getExecutor());
                    return 1;
                }))
                .then(Commands.literal("unlink").executes(ctx -> {
                    Player p = (Player) ctx.getSource().getExecutor();
                    profiles.setDiscord(p.getUniqueId(), null, null);
                    p.sendMessage(Component.text("Your Discord account is no longer linked.", NamedTextColor.GRAY));
                    return 1;
                }))
                .build();
        LiteralCommandNode<CommandSourceStack> admin = Commands.literal("profileadmin")
                .requires(s -> s.getSender().hasPermission(ADMIN))
                .then(Commands.literal("reload").executes(ctx -> {
                    try {
                        profiles.reload();
                        discord.start();
                        ctx.getSource().getSender().sendMessage(Component.text("Profiles reloaded.", NamedTextColor.GREEN));
                    } catch (Exception ex) {
                        ctx.getSource().getSender().sendMessage(Component.text("Reload failed: " + ex.getMessage(), NamedTextColor.RED));
                    }
                    return 1;
                }))
                .build();
        return List.of(profile, title, rank, region, discordCmd, admin);
    }

    private com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> grantNode(String literal, boolean grant) {
        return Commands.literal(literal).requires(s -> s.getSender().hasPermission(ADMIN))
                .then(Commands.argument("player", StringArgumentType.word()).suggests(onlineNames())
                        .then(Commands.argument("title", StringArgumentType.word()).suggests(suggest(() -> profiles.titles().keySet()))
                                .executes(ctx -> {
                                    CommandSender s = ctx.getSource().getSender();
                                    String t = StringArgumentType.getString(ctx, "title");
                                    if (!profiles.titles().containsKey(t)) {
                                        s.sendMessage(Component.text("Unknown title '" + t + "'.", NamedTextColor.RED));
                                        return 0;
                                    }
                                    String name = StringArgumentType.getString(ctx, "player");
                                    withPlayer(s, name, id -> profiles.grantTitle(id, t, grant).thenRun(() -> s.sendMessage(Component.text(
                                            (grant ? "Gave " : "Took ") + "the " + t + " title " + (grant ? "to " : "from ") + name + ".", NamedTextColor.GREEN))));
                                    return 1;
                                })));
    }
}
