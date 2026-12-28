package net.yinix.network.teleport;

import org.bukkit.Location;

public record LocationReadResult(Status status, Location location) {
    public enum Status { FOUND, NO_ROW, WORLD_NOT_LOADED, DATABASE_ERROR, TIMEOUT }
    public static LocationReadResult found(Location l){ return new LocationReadResult(Status.FOUND,l); }
    public static LocationReadResult of(Status s){ return new LocationReadResult(s,null); }
}
