package me.mysticpickaxe.folia.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class SchedulerUtil {

    public static final boolean FOLIA;

    static {
        boolean f = false;
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            f = true;
        } catch (ClassNotFoundException ignored) {
        }
        FOLIA = f;
    }

    private SchedulerUtil() {}

    // can't schedule from onDisable, plugin is already flagged disabled by then
    private static boolean runInlineWhileDisabled(Plugin plugin, Runnable task) {
        if (plugin.isEnabled()) {
            return false;
        }
        if (Bukkit.isPrimaryThread()) {
            try {
                task.run();
            } catch (RuntimeException e) {
                if (!FOLIA) throw e;
                // folia disables plugins on a thread with no region, keep going so the rest still saves
                plugin.getLogger().log(Level.WARNING, "Skipped a cleanup step while disabling", e);
            }
        }
        return true;
    }

    // entity.remove() isn't possible on folia during disable, so just keep it out of the save
    public static void removeEntity(Plugin plugin, Entity entity) {
        if (FOLIA && !plugin.isEnabled()) entity.setPersistent(false);
        else entity.remove();
    }

    public static void run(Plugin plugin, Runnable task) {
        if (runInlineWhileDisabled(plugin, task)) return;
        if (FOLIA) {
            Bukkit.getGlobalRegionScheduler().run(plugin, t -> task.run());
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    // game rules, time and weather belong to the global region
    public static void runGlobal(Plugin plugin, Runnable task) {
        if (FOLIA ? Bukkit.isGlobalTickThread() : Bukkit.isPrimaryThread()) task.run();
        else run(plugin, task);
    }

    // folia throws on any sync teleport, even inside the same region
    public static void teleport(Entity entity, Location destination) {
        if (FOLIA) entity.teleportAsync(destination, TeleportCause.PLUGIN);
        else entity.teleport(destination, TeleportCause.PLUGIN);
    }

    public static void runForEntity(Plugin plugin, Entity entity, Runnable task) {
        runForEntity(plugin, entity, task, () -> {});
    }

    public static void runForEntity(Plugin plugin, Entity entity, Runnable task, Runnable retired) {
        if (runInlineWhileDisabled(plugin, task)) return;
        if (FOLIA) {
            // null = entity already gone, and then folia never calls retired itself
            if (entity.getScheduler().run(plugin, t -> task.run(), retired) == null) retired.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    public static void runAt(Plugin plugin, Location location, Runnable task) {
        if (location == null || location.getWorld() == null) return;
        if (runInlineWhileDisabled(plugin, task)) return;
        if (FOLIA) {
            Bukkit.getRegionScheduler().run(plugin, location, t -> task.run());
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    public static void forEachPlayer(Plugin plugin, Consumer<Player> action) {
        if (!FOLIA) {
            // one task for everyone, a task per player adds up if this runs every tick
            run(plugin, () -> {
                for (Player player : Bukkit.getOnlinePlayers()) {
                    try {
                        if (player.isOnline()) action.accept(player);
                    } catch (Throwable error) {
                        plugin.getLogger().log(Level.WARNING, "Task failed for " + player.getName(), error);
                    }
                }
            });
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            runForEntity(
                    plugin,
                    player,
                    () -> {
                        if (player.isOnline()) action.accept(player);
                    });
        }
    }

    public static void runForSender(Plugin plugin, CommandSender sender, Runnable task) {
        if (sender instanceof Player player) runForEntity(plugin, player, task);
        else run(plugin, task);
    }

    public static void broadcast(Plugin plugin, String message) {
        run(
                plugin,
                () -> {
                    Bukkit.getConsoleSender().sendMessage(message);
                    forEachPlayer(plugin, player -> player.sendMessage(message));
                });
    }

    public static CancellableTask runLater(Plugin plugin, Runnable task, long ticks) {
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CancellableTask ct = new CancellableTask(cancelRef, cancelled);
        if (FOLIA) {
            var handle =
                    Bukkit.getGlobalRegionScheduler()
                            .runDelayed(
                                    plugin,
                                    t -> {
                                        if (!cancelled.get()) task.run();
                                    },
                                    Math.max(1, ticks));
            cancelRef.set(handle::cancel);
        } else {
            var bt = Bukkit.getScheduler().runTaskLater(plugin, task, ticks);
            cancelRef.set(bt::cancel);
        }
        return ct;
    }

    public static CancellableTask runLaterForEntity(
            Plugin plugin, Entity entity, Runnable task, long ticks) {
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CancellableTask ct = new CancellableTask(cancelRef, cancelled);
        if (FOLIA) {
            var handle =
                    entity.getScheduler()
                            .runDelayed(
                                    plugin,
                                    t -> {
                                        if (!cancelled.get()) task.run();
                                    },
                                    null,
                                    Math.max(1, ticks));
            if (handle != null) cancelRef.set(handle::cancel);
            else cancelled.set(true);
        } else {
            var bt = Bukkit.getScheduler().runTaskLater(plugin, task, ticks);
            cancelRef.set(bt::cancel);
        }
        return ct;
    }

    public static CancellableTask runLaterAt(
            Plugin plugin, Location location, Runnable task, long ticks) {
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CancellableTask ct = new CancellableTask(cancelRef, cancelled);
        if (location == null || location.getWorld() == null) {
            cancelled.set(true);
            return ct;
        }
        if (FOLIA) {
            var handle =
                    Bukkit.getRegionScheduler()
                            .runDelayed(
                                    plugin,
                                    location,
                                    t -> {
                                        if (!cancelled.get()) task.run();
                                    },
                                    Math.max(1, ticks));
            cancelRef.set(handle::cancel);
        } else {
            var bt = Bukkit.getScheduler().runTaskLater(plugin, task, ticks);
            cancelRef.set(bt::cancel);
        }
        return ct;
    }

    public static CancellableTask runTimer(Plugin plugin, Runnable task, long delay, long period) {
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CancellableTask ct = new CancellableTask(cancelRef, cancelled);
        if (FOLIA) {
            var handle =
                    Bukkit.getGlobalRegionScheduler()
                            .runAtFixedRate(
                                    plugin,
                                    t -> {
                                        if (!cancelled.get()) task.run();
                                    },
                                    Math.max(1, delay),
                                    Math.max(1, period));
            cancelRef.set(handle::cancel);
        } else {
            var bt = Bukkit.getScheduler().runTaskTimer(plugin, task, delay, period);
            cancelRef.set(bt::cancel);
        }
        return ct;
    }

    public static CancellableTask runTimerAt(
            Plugin plugin, Location location, Runnable task, long delay, long period) {
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CancellableTask ct = new CancellableTask(cancelRef, cancelled);
        if (location == null || location.getWorld() == null) {
            cancelled.set(true);
            return ct;
        }
        if (FOLIA) {
            var handle =
                    Bukkit.getRegionScheduler()
                            .runAtFixedRate(
                                    plugin,
                                    location,
                                    t -> {
                                        if (!cancelled.get()) task.run();
                                    },
                                    Math.max(1, delay),
                                    Math.max(1, period));
            cancelRef.set(handle::cancel);
        } else {
            var bt = Bukkit.getScheduler().runTaskTimer(plugin, task, delay, period);
            cancelRef.set(bt::cancel);
        }
        return ct;
    }

    public static CancellableTask runTimerForEntity(
            Plugin plugin, Entity entity, Runnable task, long delay, long period) {
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CancellableTask ct = new CancellableTask(cancelRef, cancelled);
        if (FOLIA) {
            var handle =
                    entity.getScheduler()
                            .runAtFixedRate(
                                    plugin,
                                    t -> {
                                        if (!cancelled.get()) task.run();
                                    },
                                    null,
                                    Math.max(1, delay),
                                    Math.max(1, period));
            if (handle != null) cancelRef.set(handle::cancel);
            else cancelled.set(true);
        } else {
            var bt = Bukkit.getScheduler().runTaskTimer(plugin, task, delay, period);
            cancelRef.set(bt::cancel);
        }
        return ct;
    }

    public static void runAsync(Plugin plugin, Runnable task) {
        if (FOLIA) {
            Bukkit.getAsyncScheduler().runNow(plugin, t -> task.run());
        } else {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        }
    }

    public static CancellableTask runTimerAsync(
            Plugin plugin, Runnable task, long delayTicks, long periodTicks) {
        AtomicReference<Runnable> cancelRef = new AtomicReference<>(() -> {});
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CancellableTask ct = new CancellableTask(cancelRef, cancelled);
        if (FOLIA) {
            var handle =
                    Bukkit.getAsyncScheduler()
                            .runAtFixedRate(
                                    plugin,
                                    t -> {
                                        if (!cancelled.get()) task.run();
                                    },
                                    Math.max(1, delayTicks) * 50L,
                                    Math.max(1, periodTicks) * 50L,
                                    TimeUnit.MILLISECONDS);
            cancelRef.set(handle::cancel);
        } else {
            var bt =
                    Bukkit.getScheduler()
                            .runTaskTimerAsynchronously(plugin, task, delayTicks, periodTicks);
            cancelRef.set(bt::cancel);
        }
        return ct;
    }

    public static void cancelById(int taskId) {
        if (!FOLIA) {
            Bukkit.getScheduler().cancelTask(taskId);
        }
    }

    public static void cancelAll(Plugin plugin) {
        if (FOLIA) {
            Bukkit.getGlobalRegionScheduler().cancelTasks(plugin);
            Bukkit.getAsyncScheduler().cancelTasks(plugin);
        } else {
            Bukkit.getScheduler().cancelTasks(plugin);
        }
    }

    public static final class CancellableTask {
        private final AtomicReference<Runnable> cancelCallback;
        private final AtomicBoolean cancelled;

        private CancellableTask(AtomicReference<Runnable> cancelCallback, AtomicBoolean cancelled) {
            this.cancelCallback = cancelCallback;
            this.cancelled = cancelled;
        }

        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                cancelCallback.get().run();
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }
}
