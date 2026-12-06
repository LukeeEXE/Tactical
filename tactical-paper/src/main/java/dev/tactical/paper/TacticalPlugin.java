package dev.tactical.paper;

import dev.tactical.paper.audit.AuditService;
import dev.tactical.paper.arena.ArenaService;
import dev.tactical.paper.command.GameCommand;
import dev.tactical.paper.command.MapCommands;
import dev.tactical.paper.command.PackCommands;
import dev.tactical.paper.pack.PackService;
import dev.tactical.paper.gui.Icons;
import dev.tactical.paper.gui.MenuService;
import dev.tactical.paper.kit.HotbarItems;
import dev.tactical.paper.kit.KitSelectService;
import dev.tactical.paper.shop.ShopService;
import dev.tactical.paper.stats.StatsTracker;
import dev.tactical.paper.hud.MatchHud;
import dev.tactical.paper.hud.HudService;
import dev.tactical.paper.hud.HudText;
import dev.tactical.paper.lobby.LobbyService;
import dev.tactical.paper.map.MapEditorService;
import dev.tactical.paper.map.MapService;
import dev.tactical.paper.vitals.VitalsService;
import dev.tactical.paper.config.ConfigService;
import dev.tactical.paper.core.ServiceRegistry;
import dev.tactical.paper.core.Tasks;
import dev.tactical.paper.match.MatchListener;
import dev.tactical.paper.match.MatchService;
import dev.tactical.paper.message.Messages;
import dev.tactical.paper.player.PlayerService;
import dev.tactical.paper.record.RecorderService;
import dev.tactical.paper.storage.Database;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.logging.Level;

/**
 * Entry point. Wires services in dependency order; they are enabled in this order and disabled in reverse.
 * If any service fails to start, the plugin disables itself instead of running half-initialised.
 */
public final class TacticalPlugin extends JavaPlugin {

    private ServiceRegistry services;

    @Override
    public void onEnable() {
        long start = System.currentTimeMillis();
        services = new ServiceRegistry(getLogger());
        Tasks tasks = new Tasks(this);
        ConfigService config = services.register(ConfigService.class, new ConfigService(this));
        Messages messages = new Messages(config);
        Database db = services.register(Database.class, new Database(config, tasks, getLogger()));
        AuditService audit = services.register(AuditService.class, new AuditService(db, getLogger()));
        RecorderService recorders = services.register(RecorderService.class, new RecorderService(config, getLogger()));
        PlayerService players = services.register(PlayerService.class, new PlayerService(this, db, getLogger()));
        HudText hudText = new HudText(config.root().resolve("resourcepack/fonts"));
        HudService hud = services.register(HudService.class, new HudService(this, config, hudText));
        LobbyService lobby = services.register(LobbyService.class, new LobbyService(config, getLogger()));
        MapService maps = services.register(MapService.class, new MapService(config, tasks, getLogger()));
        MapEditorService editor = services.register(MapEditorService.class, new MapEditorService(this, maps));
        MatchService matches = services.register(MatchService.class,
                new MatchService(this, config, db, recorders, players, messages, audit, lobby, tasks, getLogger()));
        services.register(MatchListener.class, new MatchListener(this, matches));
        ArenaService arena = services.register(ArenaService.class, new ArenaService(this, config, maps, matches, lobby, getLogger()));
        PackService pack = services.register(PackService.class, new PackService(this, config, tasks, getLogger()));
        dev.tactical.paper.minimap.MinimapService minimap = services.register(dev.tactical.paper.minimap.MinimapService.class,
                new dev.tactical.paper.minimap.MinimapService(this, maps, pack, arena, getLogger()));
        MenuService menus = services.register(MenuService.class, new MenuService(this, getLogger()));
        Icons icons = new Icons(this, config.root().resolve("gui/icons.yml"), getLogger());
        HotbarItems hotbar = new HotbarItems(this, icons);
        // Order matters: these hooks run after ArenaService's, so they act on the freshly placed players.
        StatsTracker statsTracker = services.register(StatsTracker.class, new StatsTracker(this, matches));
        dev.tactical.paper.moderation.ModerationService moderation = services.register(dev.tactical.paper.moderation.ModerationService.class,
                new dev.tactical.paper.moderation.ModerationService(this, config.root(), db, players, audit, getLogger()));
        dev.tactical.paper.moderation.ReportService reports = services.register(dev.tactical.paper.moderation.ReportService.class,
                new dev.tactical.paper.moderation.ReportService(this, db, players, matches, moderation, audit));
        dev.tactical.paper.social.IgnoreService ignores = services.register(dev.tactical.paper.social.IgnoreService.class,
                new dev.tactical.paper.social.IgnoreService(this, db, players));
        dev.tactical.paper.queue.MmrService mmr = services.register(dev.tactical.paper.queue.MmrService.class,
                new dev.tactical.paper.queue.MmrService(this, db, matches, statsTracker, getLogger()));
        dev.tactical.paper.social.AfkService afk = services.register(dev.tactical.paper.social.AfkService.class,
                new dev.tactical.paper.social.AfkService(this, id -> matches.matchOf(id).isPresent()));
        dev.tactical.paper.queue.QueueService queue = services.register(dev.tactical.paper.queue.QueueService.class,
                new dev.tactical.paper.queue.QueueService(this, config, maps, matches, mmr, menus, icons, afk, getLogger()));
        dev.tactical.paper.social.SpectateService spectate = services.register(dev.tactical.paper.social.SpectateService.class,
                new dev.tactical.paper.social.SpectateService(this, matches, arena, lobby, players));
        dev.tactical.paper.social.FriendService friends = services.register(dev.tactical.paper.social.FriendService.class,
                new dev.tactical.paper.social.FriendService(this, db, players, ignores, menus));
        friends.setMenuContext(dev.tactical.paper.social.FriendService.menuContext(icons, matches, queue, afk, spectate, arena, config));
        dev.tactical.paper.social.PartyService parties = services.register(dev.tactical.paper.social.PartyService.class,
                new dev.tactical.paper.social.PartyService(this, matches, queue, ignores, menus));
        parties.wire(friends, spectate);
        dev.tactical.paper.profile.ProfileService profiles = services.register(dev.tactical.paper.profile.ProfileService.class,
                new dev.tactical.paper.profile.ProfileService(this, config.root(), db, getLogger()));
        dev.tactical.paper.profile.ProfileUi profileUi = services.register(dev.tactical.paper.profile.ProfileUi.class,
                new dev.tactical.paper.profile.ProfileUi(this, profiles, menus,
                        id -> matches.matchOf(id).isEmpty() && !spectate.isSpectating(id), players::findByName));
        profileUi.setActions(new dev.tactical.paper.profile.ProfileActions(
                id -> matches.matchOf(id).isPresent() || queue.entryOf(id).isPresent(),
                friends::areFriends, parties::invite, friends::sendRequest, menus::refresh));
        services.register(dev.tactical.paper.lobby.LobbyHotbar.class, new dev.tactical.paper.lobby.LobbyHotbar(this)).setActions(
                new dev.tactical.paper.lobby.LobbyHotbar.Actions(
                        id -> matches.matchOf(id).isEmpty() && !spectate.isSpectating(id),
                        id -> queue.entryOf(id).isPresent(),
                        queue::openMenu, friends::openMenu, p -> profileUi.openProfile(p, p.getUniqueId()),
                        p -> {
                            if (!queue.leave(p)) p.sendMessage(net.kyori.adventure.text.Component.text("You are not in a queue.",
                                    net.kyori.adventure.text.format.NamedTextColor.RED));
                        }));
        dev.tactical.paper.hud.DamageMemory damageMemory = new dev.tactical.paper.hud.DamageMemory(matches);
        services.register(dev.tactical.paper.hud.NametagService.class, new dev.tactical.paper.hud.NametagService(this, matches, damageMemory));
        services.register(dev.tactical.paper.hud.PingService.class, new dev.tactical.paper.hud.PingService(this, matches));
        services.register(MatchHud.class, new MatchHud(this, matches, statsTracker, config, hudText)).setArenas(arena);
        KitSelectService kitSelect = services.register(KitSelectService.class, new KitSelectService(this, config, matches, menus, icons, hotbar));
        dev.tactical.paper.item.ItemService items = services.register(dev.tactical.paper.item.ItemService.class,
                new dev.tactical.paper.item.ItemService(this, config, matches));
        ShopService shops = services.register(ShopService.class, new ShopService(this, config, maps, matches, menus, icons, hotbar, getLogger()));
        hud.setMoneyProvider(shops::balance);
        hud.setSpectatorProvider(arena::spectatorTargetOf);
        services.register(dev.tactical.paper.hud.TabListService.class,
                new dev.tactical.paper.hud.TabListService(this, matches, statsTracker, config, shops::balance));
        shops.setItems(items);
        arena.setEquipper(items::equipBaseKit);
        dev.tactical.paper.item.ItemLore.install(s -> {
            int w = hud.text().ttfWidth(config.hud().bossbarFont(), s);
            return w == 0 ? dev.tactical.paper.hud.HudText.vanillaWidth(s) : w;
        }, config.hud().bossbarFont());
        shops.setKitOpener(kitSelect::openFor);
        hud.addHintProvider(kitSelect::hint);
        hud.addHintProvider(shops::hint);
        services.register(VitalsService.class, new VitalsService(this, config, p -> matches.matchOf(p.getUniqueId())
                .map(m -> !m.flow().isPaused() && m.flow().participant(p.getUniqueId()).map(x -> x.active()).orElse(false))
                .orElse(true)));
        try {
            services.enableAll();
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Tactical failed to start; disabling to protect server state", t);
            services.disableAll();
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        MapCommands mapCommands = new MapCommands(maps, editor, config, audit, lobby, tasks);
        dev.tactical.paper.kit.KitEditor kitEditor = new dev.tactical.paper.kit.KitEditor(config, menus, items, shops);
        GameCommand command = new GameCommand(config, matches, recorders, audit, messages, tasks, getPluginMeta().getVersion(),
                maps, List.of(mapCommands::attach, new PackCommands(pack, audit, tasks)::attach, items::attach, kitEditor::attach));
        dev.tactical.paper.match.ForfeitService forfeit = new dev.tactical.paper.match.ForfeitService(this, matches);
        dev.tactical.paper.chat.MatchChat chat = new dev.tactical.paper.chat.MatchChat(matches, ignores::ignores);
        getServer().getPluginManager().registerEvents(chat, this);
        enableVoice(matches, ignores);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            event.registrar().register(command.build(), "Tactical shooter commands", List.of("tactical"));
            event.registrar().register(forfeit.build(), "Vote with your team to forfeit the match");
            event.registrar().register(shops.buildRequestCommand(), "Buy a teammate's requested weapon for them");
            event.registrar().register(dev.tactical.paper.hud.KillFeed.command(), "Show eliminations in chat, on screen or both");
            event.registrar().register(chat.allCommand(), "Send a message to everyone in your match");
            event.registrar().register(queue.command(), "Queue for a match", List.of("queue"));
            for (var node : ignores.commands()) event.registrar().register(node, node.getLiteral().equals("ignore")
                    ? "Ignore a player: no chat, invites or voice from them" : "Stop ignoring a player");
            for (var node : friends.commands()) {
                switch (node.getLiteral()) {
                    case "friend" -> event.registrar().register(node, "Friends: menu, add, remove, accept, deny", List.of("friends"));
                    case "block" -> event.registrar().register(node, "Block a player from sending you friend requests");
                    default -> event.registrar().register(node, "Allow a blocked player to send you friend requests again");
                }
            }
            event.registrar().register(spectate.command(friends::areFriends), "Spectate a friend's match, or leave");
            event.registrar().register(parties.command(), "Parties: menu, invite, accept, deny, leave, kick, disband, teleport", List.of("p"));
            event.registrar().register(minimap.command(), "Regenerate minimap layouts (admins)");
            for (var node : profileUi.commands()) event.registrar().register(node, switch (node.getLiteral()) {
                case "profile" -> "Open your profile, or another player's";
                case "title" -> "Your titles: list, equip; give / take (admins)";
                case "rank" -> "Set a player's rank (admins)";
                case "region" -> "Set your region (shown on your profile)";
                case "discord" -> "Link or unlink your Discord account";
                default -> "Reload profiles.yml (admins)";
            });
            for (var node : moderation.commands()) event.registrar().register(node, switch (node.getLiteral()) {
                case "mute" -> "Mute a player in chat and/or voice chat (staff)";
                case "unmute" -> "Lift a player's mute (staff)";
                case "moderation" -> "Reload the moderation config and word lists (staff)";
                case "acknowledge" -> "Acknowledge a moderation warning with its code";
                default -> "A player's offenses and mutes (staff)";
            });
            for (var node : reports.commands()) event.registrar().register(node, node.getLiteral().equals("report")
                    ? "Report a player: cheating, afk, toxicity..." : "Open player reports (staff)");
        });
        getLogger().info("Tactical enabled in " + (System.currentTimeMillis() - start) + " ms");
    }

    private Object voice;

    /** Team voice groups when Simple Voice Chat is installed (its classes are only touched then). */
    private void enableVoice(MatchService matches, dev.tactical.paper.social.IgnoreService ignores) {
        if (getServer().getPluginManager().getPlugin("voicechat") == null) {
            getLogger().info("Simple Voice Chat is not installed: no team voice");
            return;
        }
        try {
            dev.tactical.paper.voice.MatchVoice v = new dev.tactical.paper.voice.MatchVoice(this, matches, ignores::ignores);
            if (v.enable()) {
                voice = v;
                getLogger().info("Simple Voice Chat found: team voice groups enabled");
            } else {
                getLogger().warning("Simple Voice Chat is installed but its service is not available: no team voice");
            }
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Could not hook into Simple Voice Chat: no team voice", t);
        }
    }

    @Override
    public void onDisable() {
        if (voice instanceof dev.tactical.paper.voice.MatchVoice v) v.disable();
        if (services != null) services.disableAll();
    }
}
