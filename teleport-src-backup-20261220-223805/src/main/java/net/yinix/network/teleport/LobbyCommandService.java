package net.yinix.network.teleport;

import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

public final class LobbyCommandService implements CommandExecutor, TabCompleter {
  private final DatabaseManager db; private final SchedulerUtil scheduler; private final MessageCatalog msg; private final ConfigManager config;
  private final LocationRepository locations; private final Logger logger;
  private final Map<UUID,Long> cooldown = new ConcurrentHashMap<>();
  public LobbyCommandService(DatabaseManager db, SchedulerUtil scheduler, MessageCatalog msg, ConfigManager config, LocationRepository locations, Logger logger){this.db=db;this.scheduler=scheduler;this.msg=msg;this.config=config;this.locations=locations;this.logger=logger;}
  public boolean onCommand(CommandSender s, Command c, String l, String[] a){
    if(c.getName().equalsIgnoreCase("setlobby")) return set(s,a);
    if(!(s instanceof Player p)){s.sendMessage(msg.minecraft("teleport.players-only",Map.of()));return true;}
    if(!p.hasPermission("yinix.lobby")){p.sendMessage(msg.minecraft("common.no-permission",Map.of()));return true;}
    long wait=config.getLong("teleport.lobby-cooldown-seconds",3); long now=System.currentTimeMillis(), last=cooldown.getOrDefault(p.getUniqueId(),0L);
    if(now-last<wait*1000){p.sendMessage(msg.minecraft("teleport.cooldown",Map.of("seconds",Long.toString((wait*1000-(now-last)+999)/1000))));return true;} cooldown.put(p.getUniqueId(),now);
    readAndTeleport(p, false); return true;
  }
  private void readAndTeleport(Player p, boolean retried){ scheduler.runAsync(()->{ if(!p.isOnline()) return; LocationReadResult r=locations.read("lobby"); if(!p.isOnline()) return; if(!retried&&(r.status()==LocationReadResult.Status.DATABASE_ERROR||r.status()==LocationReadResult.Status.TIMEOUT)){java.util.concurrent.CompletableFuture.delayedExecutor(100,java.util.concurrent.TimeUnit.MILLISECONDS).execute(()->readAndTeleport(p,true));return;} scheduler.runEntity(p,()->{if(!p.isOnline())return; if(r.status()!=LocationReadResult.Status.FOUND){String key=switch(r.status()){case NO_ROW->"teleport.lobby-no-location";case WORLD_NOT_LOADED->"teleport.lobby-world-unloaded";default->"teleport.lobby-read-failed";};p.sendMessage(msg.minecraft(key,Map.of()));return;} Location x=r.location(); scheduler.runRegion(x,()->{boolean ok=safe(x); scheduler.runEntity(p,()->{if(p.isOnline()&&ok)p.teleportAsync(x);else if(p.isOnline())p.sendMessage(msg.minecraft("teleport.unavailable",Map.of()));},null);});},null); }); }
  private boolean set(CommandSender s,String[] a){
    if(!s.hasPermission("yinix.setlobby")){s.sendMessage(msg.minecraft("teleport.no-permission",Map.of()));return true;}
    if(!(s instanceof Player p)){s.sendMessage(msg.minecraft("teleport.players-only",Map.of()));return true;}
    if(a.length<1||a.length>2||(!a[0].equalsIgnoreCase("lobby")&&!a[0].equalsIgnoreCase("pvp"))){s.sendMessage(msg.minecraft("teleport.setlobby-usage",Map.of()));return true;}
    Location x=p.getLocation().clone(); boolean safe=safe(x); if(!safe&&a.length<2){s.sendMessage(msg.minecraft("teleport.unsafe-confirm",Map.of()));return true;}
    scheduler.runAsync(()->{try(Connection c=db.getConnection();PreparedStatement q=c.prepareStatement("INSERT INTO teleport_locations(destination,world,x,y,z,yaw,pitch,saved_by,saved_at) VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(destination) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,z=excluded.z,yaw=excluded.yaw,pitch=excluded.pitch,saved_by=excluded.saved_by,saved_at=excluded.saved_at")){q.setString(1,a[0].toLowerCase());q.setString(2,x.getWorld().getName());q.setDouble(3,x.getX());q.setDouble(4,x.getY());q.setDouble(5,x.getZ());q.setFloat(6,x.getYaw());q.setFloat(7,x.getPitch());q.setString(8,p.getUniqueId().toString());q.setLong(9,System.currentTimeMillis()); String note=" lobby".equals(" "+a[0].toLowerCase())?" Run /setspawn at the same place if Essentials /spawn should match.":""; if(!safe) note += " Warning: this location looks unsafe; verify it before use."; String finalNote=note; scheduler.runEntity(p,()->p.sendMessage(msg.minecraft("teleport.setlobby-success",Map.of("destination",a[0].toLowerCase(),"note",finalNote))),null);}catch(Exception e){scheduler.runEntity(p,()->p.sendMessage(msg.minecraft("teleport.database-error",Map.of())),null);}}); return true;
  }
  private Location read(String key){try(Connection c=db.getConnection();PreparedStatement q=c.prepareStatement("SELECT world,x,y,z,yaw,pitch FROM teleport_locations WHERE destination=?")){q.setString(1,key);try(ResultSet r=q.executeQuery()){if(!r.next())return null;World w=Bukkit.getWorld(r.getString(1));if(w==null)return null;return new Location(w,r.getDouble(2),r.getDouble(3),r.getDouble(4),r.getFloat(5),r.getFloat(6));}}catch(Exception e){return null;}}
  private void teleport(Player p,Location x){if(x==null){p.sendMessage(msg.minecraft("teleport.unavailable",Map.of()));return;}p.teleportAsync(x);}
  private boolean safe(Location x){return x.getWorld()!=null&&x.getY()>x.getWorld().getMinHeight()&&x.getBlock().getType().isAir()&&x.clone().add(0,-1,0).getBlock().getType().isSolid();}
  public List<String> onTabComplete(CommandSender s,Command c,String alias,String[] args){if(c.getName().equalsIgnoreCase("setlobby")&&args.length==1)return List.of("lobby","pvp");return List.of();}
}
