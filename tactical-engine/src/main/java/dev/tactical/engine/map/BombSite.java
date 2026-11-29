package dev.tactical.engine.map;

import dev.tactical.engine.geo.SiteOutline;

/** A bomb site: its outline (any shape, no height limit). */
public record BombSite(String id, String displayName, SiteOutline outline) {
}
