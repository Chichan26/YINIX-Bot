package net.yinix.network.teleport;

import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class NetworkTeleportService implements CommandExecutor, TabCompleter {
    private static final EnumSet<Material> HAZARDS = EnumSet.of(
            Material.LAVA, Material.FIRE, Material.SOUL_FIRE, Material.MAGMA_BLOCK,
            Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.CACTUS, Material.POWDER_SNOW
    );

    private final Plugin plugin;
    private final net.yinix.network.storage.DatabaseManager db;
    private final SchedulerUtil scheduler;
    private final MessageCatalog msg;
    private final ConfigManager cfg;
    private final SurvivalLocationListener survivalLocations;
    private final LocationRepository locations;
    private final TeleportEffects effects;

    public NetworkTeleportService(Plugin plugin, net.yinix.network.storage.DatabaseManager db,
                                  SchedulerUtil scheduler, MessageCatalog msg, ConfigManager cfg,
                                  SurvivalLocationListener survivalLocations, LocationRepository locations,
                                  TeleportEffects effects) {
        this.plugin = plugin;
        this.db = db;
        this.scheduler = scheduler;
        this.msg = msg;
        this.cfg = cfg;
        this.survivalLocations = survivalLocations;
        this.locations = locations;
        this.effects = effects;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(msg.minecraft("teleport.players-only", Map.of()));
            return true;
        }
        String name = command.getName().toLowerCase();
        if (!player.hasPermission("yinix." + name)) {
            player.sendMessage(msg.minecraft("common.no-permission", Map.of()));
            return true;
        }
        if (name.equals("survival")) {
            if (cfg.getSurvivalWorlds().contains(player.getWorld().getName())) {
                player.sendMessage(msg.minecraft("teleport.already-in-survival", Map.of()));
                return true;
            }
            scheduler.runAsync(() -> {
                LocationReadResult result = readSurvival(player.getUniqueId());
                if (cfg.getBoolean("join-teleport.debug", false)) {
                    plugin.getLogger().info("Survival teleport: uuid=" + player.getUniqueId()
                            + " status=" + result.status().name());
                }
                if (result.status() == LocationReadResult.Status.NO_ROW) {
                    String worldName = cfg.getString("survival-destination.world", "");
                    World world = worldName.isBlank() ? null : Bukkit.getWorld(worldName);
                    if (world == null) {
                        plugin.getLogger().warning("Survival teleport unavailable: destination world not loaded");
                        scheduler.runEntity(player, () -> player.sendMessage(msg.minecraft("teleport.survival-unavailable", Map.of())), null);
                    } else {
                        teleportDestination(player, world.getSpawnLocation(), "survival", "teleport.unavailable");
                    }
                    return;
                }
                if (result.status() != LocationReadResult.Status.FOUND) {
                    plugin.getLogger().warning("Survival teleport unavailable: status=" + result.status().name());
                    scheduler.runEntity(player, () -> player.sendMessage(msg.minecraft("teleport.survival-unavailable", Map.of())), null);
                    return;
                }
                teleportDestination(player, result.location(), "survival", "teleport.unavailable");
            });
            return true;
        }
        if (name.equals("pvp")) {
            survivalLocations.saveIfInSurvival(player);
            scheduler.runAsync(() -> {
                LocationReadResult result = locations.read("pvp");
                if (result.status() == LocationReadResult.Status.FOUND) {
                    teleportDestination(player, result.location(), "pvp", "teleport.pvp-unavailable");
                    return;
                }
                if (result.status() == LocationReadResult.Status.NO_ROW) {
                    String worldName = cfg.getString("worlds.pvp", "pvplobby");
                    World world = worldName.isBlank() ? null : Bukkit.getWorld(worldName);
                    if (world != null) {
                        teleportDestination(player, world.getSpawnLocation(), "pvp", "teleport.pvp-unavailable");
                        return;
                    }
                }
                plugin.getLogger().warning("PvP teleport unavailable: status=" + result.status().name());
                scheduler.runEntity(player, () -> player.sendMessage(msg.minecraft("teleport.pvp-unavailable", Map.of())), null);
            });
            return true;
        }
        return true;
    }

    private void teleportDestination(Player player, Location destination, String arrivalKey, String unavailableKey) {
        scheduler.runRegion(destination, () -> {
            boolean ok = isSafe(destination);
            scheduler.runEntity(player, () -> {
                if (player.isOnline() && ok) {
                    effects.departure(player);
                    player.teleportAsync(destination).thenAccept(done -> {
                        if (done) {
                            player.getScheduler().run(plugin, t -> {
                                effects.arrival(player);
                                showArrival(player, arrivalKey);
                            }, null);
                        }
                    });
                } else if (player.isOnline()) {
                    plugin.getLogger().warning(arrivalKey + " teleport unavailable: unsafe destination");
                    player.sendMessage(msg.minecraft(unavailableKey, Map.of()));
                }
            }, null);
        });
    }

    private void showArrival(Player p, String key) {
        try {
            if (cfg.getBoolean("teleport-effects.titles.enabled", true)) {
                p.showTitle(net.kyori.adventure.title.Title.title(
                        msg.minecraftBody("teleport.arrive-" + key + "-title", Map.of()),
                        msg.minecraftBody("teleport.arrive-" + key + "-subtitle", Map.of()),
                        net.kyori.adventure.title.Title.Times.times(Duration.ofMillis(300), Duration.ofMillis(2000), Duration.ofMillis(600))
                ));
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Teleport arrival title failed: " + e.getClass().getSimpleName());
        }
    }

    private LocationReadResult readSurvival(UUID u) {
        try (Connection c = db.getConnection();
             PreparedStatement q = c.prepareStatement("SELECT world,x,y,z,yaw,pitch FROM survival_locations WHERE mc_uuid=?")) {
            q.setString(1, u.toString());
            try (ResultSet r = q.executeQuery()) {
                if (!r.next()) return LocationReadResult.of(LocationReadResult.Status.NO_ROW);
                World w = Bukkit.getWorld(r.getString(1));
                if (w == null) return LocationReadResult.of(LocationReadResult.Status.WORLD_NOT_LOADED);
                return LocationReadResult.found(new Location(w, r.getDouble(2), r.getDouble(3), r.getDouble(4), r.getFloat(5), r.getFloat(6)));
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Survival location read failed: " + e.getClass().getSimpleName());
            return LocationReadResult.of(LocationReadResult.Status.DATABASE_ERROR);
        }
    }

    static boolean isSafe(Location x) {
        if (x == null || x.getWorld() == null || x.getY() <= x.getWorld().getMinHeight()) return false;
        var feet = x.getBlock();
        var head = x.clone().add(0, 1, 0).getBlock();
        var upper = x.clone().add(0, 1.79, 0).getBlock();
        var below = x.clone().add(0, -1, 0).getBlock();
        if (HAZARDS.contains(feet.getType()) || HAZARDS.contains(head.getType())
                || HAZARDS.contains(upper.getType()) || HAZARDS.contains(below.getType())
                || !head.isPassable() || !upper.isPassable()) {
            return false;
        }
        boolean standingOnFeet = !feet.isPassable() && x.getY() >= feet.getBoundingBox().getMaxY() - 0.01;
        if (!feet.isPassable() && !standingOnFeet) return false;
        return standingOnFeet || !below.isPassable() || feet.getType() == Material.WATER;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of();
    }
}
