package net.yinix.network.core;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

/**
 * Folia/CanvasMC-safe scheduler wrappers. Never uses legacy BukkitScheduler.
 */
public final class SchedulerUtil {
    private final Plugin plugin;

    public SchedulerUtil(Plugin plugin) {
        this.plugin = plugin;
    }

    public void runAsync(Runnable task) {
        Bukkit.getAsyncScheduler().runNow(plugin, scheduled -> task.run());
    }

    public void runRegion(Location location, Runnable task) {
        Bukkit.getRegionScheduler().run(plugin, location, scheduled -> task.run());
    }

    public void runEntity(Entity entity, Runnable task, Runnable retired) {
        entity.getScheduler().run(plugin, scheduled -> task.run(), retired);
    }

    public void runGlobal(Runnable task) {
        Bukkit.getGlobalRegionScheduler().run(plugin, scheduled -> task.run());
    }
}
