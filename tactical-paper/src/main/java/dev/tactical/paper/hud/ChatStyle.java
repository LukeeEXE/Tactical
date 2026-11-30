package dev.tactical.paper.hud;

import dev.tactical.engine.pack.HudGlyphs;
import dev.tactical.engine.team.TeamId;
import dev.tactical.paper.match.GameMatch;
import dev.tactical.paper.match.MatchMember;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;

import java.util.UUID;

/**
 * Chat line format: {@code [icon] message}, with players shown as {@code <team icon> <head> Name} in their team
 * colour. Icons are original pixel art from the resource pack ({@code tactical:hud_chat}); without the pack the
 * brackets simply hold nothing.
 */
public final class ChatStyle {

    private static final Key FONT = Key.key("tactical", "hud_chat");

    private ChatStyle() {
    }

    public static Component icon(char glyph) {
        return Component.text(String.valueOf(glyph)).font(FONT).color(NamedTextColor.WHITE);
    }

    /** Width the icon takes in chat (for pixel layouts). */
    public static int advance(char glyph) {
        return HudGlyphs.chatAdvance(glyph);
    }

    /**
     * The warning icon in the message's colour: its aqua, red or yellow art (drawn untinted) for those colours, else
     * the grey icon tinted. Returns {@code 0} when no coloured art fits.
     */
    private static char colouredWarning(TextColor c) {
        int r = c.red(), g = c.green(), b = c.blue();
        if (b > 150 && g > 150 && r < 120) return HudGlyphs.CHAT_WARNING_AQUA;         // aqua / dark aqua
        if (r > 150 && g < 110 && b < 110) return HudGlyphs.CHAT_WARNING_RED;           // red
        if (r > 120 && g < 40 && b < 40) return HudGlyphs.CHAT_WARNING_RED;             // dark red
        if (r > 200 && g > 150 && b < 110) return HudGlyphs.CHAT_WARNING_YELLOW;        // yellow / gold
        if (Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) < 24 && r >= 60 && r <= 200)
            return HudGlyphs.CHAT_WARNING_GRAY;                                         // grey / dark grey
        return 0;
    }

    /** {@code [icon] body} with the icon and its brackets in the message's colour. */
    public static Component line(char glyph, TextColor iconColor, Component body) {
        Component ic = icon(glyph).color(iconColor);
        if (glyph == HudGlyphs.CHAT_WARNING) {
            char coloured = colouredWarning(iconColor);
            if (coloured != 0) ic = icon(coloured); // its own colours
        } else if (glyph == HudGlyphs.CHAT_CHECK || glyph == HudGlyphs.CHAT_MONEY) {
            ic = icon(glyph); // the green tick art
        }
        return Component.text()
                .append(Component.text("[", iconColor)).append(ic).append(Component.text("] ", iconColor))
                .append(body)
                .build();
    }

    private static volatile java.util.function.Function<String, Component> kitNames =
            id -> Component.text(id.isEmpty() ? id : Character.toUpperCase(id.charAt(0)) + id.substring(1), NamedTextColor.WHITE);

    /** Installed by the kit menu: a kit's name (capitalised) with its kit-menu tooltip on hover. */
    public static void setKitNames(java.util.function.Function<String, Component> f) {
        kitNames = f;
    }

    /** A kit's name for chat (capitalised; hovering shows the kit's tooltip). */
    public static Component kitName(String kitId) {
        return kitNames.apply(kitId);
    }

    /**
     * A round box "[W]", "[L]" or "[/]" in Pinch, all the same width: 1 px inside each bracket and narrower letters
     * padded to the width of W.
     */
    public static Component roundBox(String letter, TextColor color) {
        net.kyori.adventure.key.Key pinch = Key.key("tactical", dev.tactical.paper.item.ItemLore.pinchFont());
        int widest = dev.tactical.paper.item.ItemLore.pinchWidth("W");
        int w = dev.tactical.paper.item.ItemLore.pinchWidth(letter);
        int left = 1 + (widest - w) / 2, right = 1 + (widest - w) - (widest - w) / 2;
        return Component.text()
                .append(Component.text("[", color).font(pinch)).append(dev.tactical.paper.hud.TextOffsets.space(left))
                .append(Component.text(letter, color).font(pinch)).append(dev.tactical.paper.hud.TextOffsets.space(right))
                .append(Component.text("]", color).font(pinch)).build();
    }

    /** The team icon (one grey icon, tinted with the team's colour). Used everywhere a team is marked. */
    public static Component teamIcon(TeamId team) {
        return icon(HudGlyphs.CHAT_TEAM).color(TeamStyle.color(team));
    }

    /** {@code [icon] body}: an icon in its own art colours, light grey brackets (e.g. death messages). */
    public static Component line(char glyph, Component body) {
        return Component.text()
                .append(Component.text("[", NamedTextColor.GRAY)).append(icon(glyph)).append(Component.text("] ", NamedTextColor.GRAY))
                .append(body)
                .build();
    }

    /** Team icon, head and coloured name of a match member. */
    public static Component player(GameMatch match, UUID id) {
        MatchMember m = match.member(id).orElse(null);
        if (m == null) return Component.text("?", NamedTextColor.GRAY);
        Component shield = teamIcon(m.team());
        Component head = m.virtual() ? Component.text("●", TeamStyle.color(m.team())) : Heads.text(m.uuid(), m.name());
        return Component.text().append(shield).append(Component.text(" ")).append(head).append(Component.text(" "))
                .append(Component.text(m.name(), TeamStyle.color(m.team()))).build();
    }

    /** A team named by its current role, with its team icon. */
    public static Component team(GameMatch match, TeamId team) {
        Component shield = teamIcon(team);
        return Component.text().append(shield).append(Component.text(" ")).append(TeamStyle.name(match.flow(), team)).build();
    }
}
