package me.mysticpickaxe.folia.listener;

import me.mysticpickaxe.folia.scheduler.SchedulerUtil;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

public class VoidProtectionListener implements Listener {

    private static final String PATH = "void-protection.";

    private final JavaPlugin plugin;
    private final Predicate<Player> inCombat;
    // void damage keeps ticking while the async teleport is running
    private final Set<UUID> rescuing = ConcurrentHashMap.newKeySet();

    public VoidProtectionListener(JavaPlugin plugin, Predicate<Player> inCombat) {
        this.plugin = plugin;
        this.inCombat = inCombat;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVoidDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.VOID
                || !(event.getEntity() instanceof Player player)) {
            return;
        }
        var config = this.plugin.getConfig();
        if (!config.getBoolean(PATH + "enabled", false)) {
            return;
        }
        List<String> worlds = config.getStringList(PATH + "worlds");
        if (!worlds.isEmpty() && !worlds.contains(player.getWorld().getName())) {
            return;
        }
        if (config.getBoolean(PATH + "skip-in-combat", true)
                && this.inCombat.test(player)) {
            return;
        }

        event.setCancelled(true);
        player.setFallDistance(0);
        if (!this.rescuing.add(player.getUniqueId())) {
            return;
        }
        Location spawn = Bukkit.getWorlds().get(0).getSpawnLocation();
        player.teleportAsync(spawn)
                .whenComplete(
                        (success, error) ->
                                SchedulerUtil.runForEntity(
                                        this.plugin,
                                        player,
                                        () -> finishRescue(player, Boolean.TRUE.equals(success)),
                                        () -> this.rescuing.remove(player.getUniqueId())));
    }

    private void finishRescue(Player player, boolean success) {
        this.rescuing.remove(player.getUniqueId());
        player.setFallDistance(0);
        if (!success) return;
        player.playSound(player.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1.0F, 1.0F);
        player.sendMessage("§aYou were saved from the void");
    }
}
