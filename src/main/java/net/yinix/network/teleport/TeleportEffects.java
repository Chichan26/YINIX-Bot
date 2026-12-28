package net.yinix.network.teleport;

import net.yinix.network.config.ConfigManager;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.SoundCategory;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class TeleportEffects {
    private final Plugin plugin;
    private final ConfigManager config;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    public TeleportEffects(Plugin plugin, ConfigManager config) { this.plugin=plugin; this.config=config; }

    // Call on the player's own thread.
    public void countdownTick(Player p, int elapsedTicks, int totalTicks) {
        if (!config.getBoolean("teleport-effects.enabled", true)) return;
        double progress=Math.max(0,Math.min(1,elapsedTicks/(double)totalTicks));
        String particle=config.getString("teleport-effects.countdown.particle", "");
        int count=Math.max(1,(int)config.getLong("teleport-effects.countdown.particle-count",6)/2);
        for (int i=0;i<2;i++) {
            double angle=progress*6*Math.PI+(i==0?0:Math.PI), radius=1.2-0.8*progress, height=progress*1.8;
            spawn(p,particle,p.getLocation().add(Math.cos(angle)*radius,height,Math.sin(angle)*radius),count,.05,.05,.05,0);
        }
        if (elapsedTicks%20==0) play(p,config.getString("teleport-effects.countdown.sound", ""),config.getDouble("teleport-effects.countdown.volume",.35f),(float)(config.getDouble("teleport-effects.countdown.pitch-start",.7)+(config.getDouble("teleport-effects.countdown.pitch-end",1.5)-config.getDouble("teleport-effects.countdown.pitch-start",.7))*progress));
    }

    // Call on the player's own thread.
    public void departure(Player p) { effect(p,"departure"); }
    // Call on the player's own thread.
    public void arrival(Player p) { effect(p,"arrival"); }
    // Call on the player's own thread.
    public void cancelled(Player p) {
        if (!config.getBoolean("teleport-effects.enabled", true)) return;
        try { p.clearTitle(); } catch (Exception e) { warn("title:clear"); }
        play(p,config.getString("teleport-effects.cancel.sound", ""),config.getDouble("teleport-effects.cancel.volume",.5),config.getDouble("teleport-effects.cancel.pitch",.6));
    }
    public String[] progressBar(int elapsedTicks, int totalTicks) {
        double progress=Math.max(0,Math.min(1,elapsedTicks/(double)totalTicks));
        int length=Math.max(0,(int)config.getLong("teleport-effects.bar-length",10));
        int filled=(int)Math.round(progress*length);
        return new String[]{repeat(config.getString("teleport-effects.bar-filled","▰"),filled),repeat(config.getString("teleport-effects.bar-empty","▱"),length-filled)};
    }
    private String repeat(String value,int count) { return value==null?"":value.repeat(Math.max(0,count)); }

    private void effect(Player p,String key) {
        if (!config.getBoolean("teleport-effects.enabled", true)) return;
        Location l=p.getLocation();
        play(p,config.getString("teleport-effects."+key+".sound", ""),config.getDouble("teleport-effects."+key+".volume",.8),config.getDouble("teleport-effects."+key+".pitch",1.0));
        spawn(p,config.getString("teleport-effects."+key+".particle", ""),l.clone().add(0,1,0),(int)config.getLong("teleport-effects."+key+".particle-count",90),.4,.8,.4,.2);
        spawn(p,config.getString("teleport-effects."+key+".particle2", ""),l.clone().add(0,1,0),(int)config.getLong("teleport-effects."+key+".particle2-count",40),.2,.4,.2,.2);
    }
    private void play(Player p,String key,double volume,double pitch) {
        if (key==null||key.isBlank()) return;
        try { p.getWorld().playSound(p.getLocation(),key,SoundCategory.PLAYERS,(float)volume,(float)pitch); }
        catch (Exception e) { warn("sound:"+key); }
    }
    private void spawn(Player p,String key,Location l,int count,double ox,double oy,double oz,double speed) {
        if (key==null||key.isBlank()) return;
        try { p.getWorld().spawnParticle(Particle.valueOf(key.toUpperCase()),l,count,ox,oy,oz,speed); }
        catch (Exception e) { warn("particle:"+key); }
    }
    private void warn(String key) { if (warned.add(key)) plugin.getLogger().warning("Invalid teleport effect: "+key); }
}
