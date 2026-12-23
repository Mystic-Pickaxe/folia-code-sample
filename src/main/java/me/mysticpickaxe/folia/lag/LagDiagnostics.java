package me.mysticpickaxe.folia.lag;

import me.mysticpickaxe.folia.scheduler.SchedulerUtil;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.HandlerList;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class LagDiagnostics implements Listener {
    private static final String BASE = "lag-diagnostics.";
    private final JavaPlugin plugin;
    private final LagAlertPolicy alertPolicy = new LagAlertPolicy();
    private final SparkTps spark = new SparkTps();
    // per chunk, not per block. big machines are hundreds of blocks doing a little each
    private final Map<ChunkKey, ChunkActivity> signals = new ConcurrentHashMap<>();
    private final LongAdder chunkLoads = new LongAdder();
    private final AtomicLong sampledTicks = new AtomicLong();
    private final int sampleSeconds;
    private final int sampleRate;
    private final int maxSignalSites;
    private final int maxChunks;
    private final int entityThreshold;
    private final int maxEntitiesInspected;
    private final int minSignalSamples;
    private final double chunkEventsPerTick;
    private final int minChunkLoadSamples;
    private final int maxReportedHotspots;
    private final int requiredSamples;
    private final long cooldownMillis;
    private volatile boolean sampling;
    private volatile long sampleDeadlineNanos;
    private volatile boolean stopped;
    private boolean diagnosing;
    private volatile boolean signalLimitReached;
    private final Object signalLock = new Object();
    private volatile List<String> lastReport = List.of();
    private SchedulerUtil.CancellableTask finishTask;
    private SchedulerUtil.CancellableTask tickCounter;
    private int playerCursor;
    private double incidentTps;
    private double incidentThreshold;
    private String incidentSource;
    private long mainThreadId = -1;
    private LagSystemSignals.Snapshot incidentStart;
    private volatile LagSystemSignals.Snapshot incidentEnd;

    public LagDiagnostics(JavaPlugin plugin) {
        this.plugin = plugin;
        var config = plugin.getConfig();
        sampleSeconds = clamp(config.getInt(BASE + "sample-seconds", 8), 3, 30);
        sampleRate = clamp(config.getInt(BASE + "event-sample-rate", 8), 1, 64);
        maxSignalSites = clamp(config.getInt(BASE + "max-signal-sites", 256), 32, 1024);
        maxChunks = clamp(config.getInt(BASE + "max-entity-chunks", 3), 0, 12);
        entityThreshold = clamp(config.getInt(BASE + "entity-threshold", 80), 20, 5000);
        maxEntitiesInspected = clamp(config.getInt(BASE + "max-entities-inspected", 256), 32, 512);
        minSignalSamples = clamp(config.getInt(BASE + "min-signal-samples", 12), 2, 1000);
        chunkEventsPerTick = Math.max(1, Math.min(10_000,
                config.getDouble(BASE + "chunk-events-per-tick", 20)));
        minChunkLoadSamples = clamp(config.getInt(BASE + "min-chunk-load-samples", 8), 2, 1000);
        maxReportedHotspots = clamp(config.getInt(BASE + "max-reported-hotspots", 3), 1, 6);
        requiredSamples = clamp(config.getInt(BASE + "consecutive-low-samples", 2), 1, 6);
        cooldownMillis = clamp(config.getInt(BASE + "cooldown-seconds", 120), 15, 3600) * 1000L;
    }

    public double measure(double fallbackTps) {
        return spark.pollOr(fallbackTps);
    }

    // call from a sync timer (global region on folia)
    public void onTps(double tps, double threshold) {
        if (!SchedulerUtil.FOLIA) mainThreadId = Thread.currentThread().threadId();
        if (stopped || !plugin.getConfig().getBoolean(BASE + "enabled", true)) return;
        if (diagnosing || !alertPolicy.shouldAlert(tps, threshold, requiredSamples,
                System.nanoTime() / 1_000_000L, cooldownMillis)) return;
        diagnosing = true;
        incidentTps = tps;
        incidentThreshold = threshold;
        incidentSource = spark.usedForLastSample() ? "spark 5s TPS" : "tick interval";
        incidentStart = LagSystemSignals.capture(mainThreadId);
        incidentEnd = null;
        signalLimitReached = false;
        sampleDeadlineNanos = System.nanoTime() + sampleSeconds * 1_000_000_000L;
        signals.clear();
        chunkLoads.reset();
        sampledTicks.set(0);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        sampling = true;
        // count ticks instead of seconds, machines fire less per second when tps is low
        tickCounter = SchedulerUtil.runTimer(plugin, () -> {
            if (sampling) sampledTicks.incrementAndGet();
        }, 1L, 1L);
        send(List.of("§c[Lag Alert] §fTPS " + format(tps) + "§7 is below §f" + format(threshold)
                + "§7. Checking JVM and nearby activity for " + sampleSeconds + "s."));
        finishTask = SchedulerUtil.runTimerAsync(plugin, () -> {
            if (!stopped && sampling && System.nanoTime() >= sampleDeadlineNanos) {
                incidentEnd = LagSystemSignals.capture(mainThreadId);
                sampling = false;
                SchedulerUtil.run(plugin, this::finish);
            }
        }, 20L, 20L);
    }

    public List<String> lastReport() {
        return lastReport;
    }

    public void shutdown() {
        stopped = true;
        sampling = false;
        if (finishTask != null) finishTask.cancel();
        if (tickCounter != null) tickCounter.cancel();
        HandlerList.unregisterAll(this);
        signals.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRedstone(BlockRedstoneEvent event) {
        if (!sampleEvent()) return;
        if (event.getOldCurrent() != event.getNewCurrent())
            record(event.getBlock().getLocation(), SignalKind.REDSTONE);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent event) {
        if (!sampleEvent()) return;
        record(event.getSource().getLocation(), SignalKind.HOPPER);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!sampleEvent()) return;
        record(event.getBlock().getLocation(), SignalKind.PISTON);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!sampleEvent()) return;
        record(event.getBlock().getLocation(), SignalKind.PISTON);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent event) {
        if (!sampleEvent()) return;
        record(event.getBlock().getLocation(), SignalKind.DISPENSER);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (sampleEvent()) chunkLoads.increment();
    }

    private boolean sampleEvent() {
        return sampling && System.nanoTime() < sampleDeadlineNanos
                && (sampleRate == 1 || ThreadLocalRandom.current().nextInt(sampleRate) == 0);
    }

    private void record(Location location, SignalKind kind) {
        if (!sampling || location == null || location.getWorld() == null) return;
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        ChunkKey key = new ChunkKey(location.getWorld().getName(), x >> 4, z >> 4);
        ChunkActivity activity = signals.get(key);
        if (activity == null) {
            // events come in from several region threads, lock so we don't go over the cap
            synchronized (signalLock) {
                if (!sampling) return;
                activity = signals.get(key);
                if (activity == null) {
                    if (signals.size() >= maxSignalSites) { signalLimitReached = true; return; }
                    activity = new ChunkActivity();
                    signals.put(key, activity);
                }
            }
        }
        activity.add(kind, x, y, z);
    }

    static List<ChunkHit> busyChunks(Map<ChunkKey, ChunkActivity> signals, long ticks, int sampleRate,
                                     int minSamples, double eventsPerTick, int limit) {
        long safeTicks = Math.max(1, ticks);
        return signals.entrySet().stream()
                .map(entry -> entry.getValue().snapshot(entry.getKey(), safeTicks, sampleRate))
                .filter(hit -> hit.sampled() >= minSamples && hit.eventsPerTick() >= eventsPerTick)
                .sorted(Comparator.comparingDouble(ChunkHit::eventsPerTick).reversed())
                .limit(limit).toList();
    }

    private void finish() {
        if (stopped) return;
        sampling = false;
        if (finishTask != null) finishTask.cancel();
        if (tickCounter != null) tickCounter.cancel();
        HandlerList.unregisterAll(this);
        LagSystemSignals.Evidence system = LagSystemSignals.evaluate(
                incidentStart, incidentEnd == null ? LagSystemSignals.capture(mainThreadId) : incidentEnd);
        long sampledChunkLoads = chunkLoads.sum();
        long ticks = sampledTicks.get();
        List<ChunkHit> hits = busyChunks(signals, ticks, sampleRate, minSignalSamples,
                chunkEventsPerTick, maxReportedHotspots);
        synchronized (signalLock) { signals.clear(); }
        List<ChunkRef> crowded = crowdedChunks();
        gatherPlayerChunks().thenAccept(playerChunks -> SchedulerUtil.run(plugin, () -> {
            if (stopped) return;
            Set<ChunkRef> candidates = new LinkedHashSet<>(crowded);
            for (ChunkHit hit : hits) {
                World world = Bukkit.getWorld(hit.key().world());
                if (world != null) candidates.add(new ChunkRef(world, hit.key().x(), hit.key().z()));
            }
            candidates.addAll(playerChunks);
            List<CompletableFuture<EntityHotspot>> inspections = new ArrayList<>();
            for (ChunkRef chunk : candidates) {
                if (inspections.size() >= maxChunks) break;
                inspections.add(inspect(chunk));
            }
            CompletableFuture.allOf(inspections.toArray(CompletableFuture[]::new))
                    .completeOnTimeout(null, 5, TimeUnit.SECONDS)
                    .thenRun(() -> SchedulerUtil.run(plugin,
                            () -> report(hits, ticks, inspections, system, sampledChunkLoads)));
        }));
    }

    // finds farms in chunk loaded areas with nobody around.
    // paper only, on folia we can't touch entities in other regions from here
    private List<ChunkRef> crowdedChunks() {
        if (maxChunks == 0 || SchedulerUtil.FOLIA) return List.of();
        record Counted(ChunkRef ref, int count) {}
        List<Counted> counted = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            Map<Long, int[]> perChunk = new HashMap<>();
            for (Entity entity : world.getEntities()) {
                if (entity instanceof Player) continue;
                Location at = entity.getLocation();
                long key = ((long) (at.getBlockX() >> 4) << 32) ^ ((at.getBlockZ() >> 4) & 0xffffffffL);
                perChunk.computeIfAbsent(key, ignored -> new int[1])[0]++;
            }
            perChunk.forEach((key, count) -> {
                if (count[0] >= entityThreshold)
                    counted.add(new Counted(new ChunkRef(world, (int) (key >> 32), (int) (long) key), count[0]));
            });
        }
        return counted.stream().sorted(Comparator.comparingInt(Counted::count).reversed())
                .limit(maxChunks).map(Counted::ref).toList();
    }

    private CompletableFuture<List<ChunkRef>> gatherPlayerChunks() {
        if (maxChunks == 0) return CompletableFuture.completedFuture(List.of());
        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        if (players.isEmpty()) return CompletableFuture.completedFuture(List.of());
        int count = Math.min(maxChunks, players.size());
        List<CompletableFuture<ChunkRef>> futures = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Player player = players.get((playerCursor + i) % players.size());
            CompletableFuture<ChunkRef> future = new CompletableFuture<>();
            future.completeOnTimeout(null, 5, TimeUnit.SECONDS);
            futures.add(future);
            SchedulerUtil.runForEntity(plugin, player, () -> {
                if (!player.isOnline()) { future.complete(null); return; }
                Location location = player.getLocation();
                future.complete(new ChunkRef(location.getWorld(),
                        location.getBlockX() >> 4, location.getBlockZ() >> 4));
            }, () -> future.complete(null));
        }
        playerCursor = (playerCursor + count) % players.size();
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> futures.stream().map(CompletableFuture::join)
                        .filter(ref -> ref != null).toList());
    }

    private CompletableFuture<EntityHotspot> inspect(ChunkRef ref) {
        CompletableFuture<EntityHotspot> result = new CompletableFuture<>();
        result.completeOnTimeout(null, 5, TimeUnit.SECONDS);
        Location anchor = new Location(ref.world(), (ref.x() << 4) + 8,
                ref.world().getMinHeight(), (ref.z() << 4) + 8);
        SchedulerUtil.runAt(plugin, anchor, () -> {
            try {
                if (stopped || result.isDone()) { result.complete(null); return; }
                if (!ref.world().isChunkLoaded(ref.x(), ref.z())) { result.complete(null); return; }
                Chunk chunk = ref.world().getChunkAt(ref.x(), ref.z());
                Entity[] entities = chunk.getEntities();
                if (entities.length < entityThreshold) { result.complete(null); return; }
                int inspected = Math.min(entities.length, maxEntitiesInspected);
                int nonPlayers = 0;
                Map<EntityType, Integer> types = new EnumMap<>(EntityType.class);
                Map<Cell, CellCount> cells = new HashMap<>();
                for (int i = 0; i < inspected; i++) {
                    Entity entity = entities[i];
                    if (entity instanceof Player) continue;
                    nonPlayers++;
                    types.merge(entity.getType(), 1, Integer::sum);
                    Location at = entity.getLocation();
                    Cell cell = new Cell(at.getBlockX() >> 2, at.getBlockY() >> 2, at.getBlockZ() >> 2);
                    cells.computeIfAbsent(cell, ignored -> new CellCount(at)).count++;
                }
                int estimatedNonPlayers = (int) Math.round((double) nonPlayers * entities.length / inspected);
                if (estimatedNonPlayers < entityThreshold) { result.complete(null); return; }
                CellCount hottest = cells.values().stream()
                        .max(Comparator.comparingInt(value -> value.count)).orElse(null);
                if (hottest == null) { result.complete(null); return; }
                Location at = hottest.location;
                result.complete(new EntityHotspot(ref.world().getName(), at.getBlockX(), at.getBlockY(),
                        at.getBlockZ(), estimatedNonPlayers, describeEntities(types, nonPlayers)));
            } catch (Exception exception) {
                result.complete(null);
            }
        });
        return result;
    }

    static String describeEntities(Map<EntityType, Integer> types, int total) {
        var top = types.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
        if (top == null || top.getValue() * 2 < total) return "entity";
        if (top.getKey() == EntityType.ITEM) return "dropped item";
        if (top.getKey() == EntityType.EXPERIENCE_ORB) return "experience orb";
        return top.getKey().name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private void report(List<ChunkHit> hits, long ticks, List<CompletableFuture<EntityHotspot>> inspections,
                        LagSystemSignals.Evidence system, long sampledChunkLoads) {
        if (stopped) return;
        List<String> lines = new ArrayList<>();
        lines.add("§c[Lag Report] §fTPS " + format(incidentTps) + " §7(" + incidentSource + ").");
        boolean foundEvidence = false;
        if (system.gcPressure()) {
            lines.add("§ePossible GC pressure: §f" + system.gcMillis() + "ms §7collection time during sampling."
                    + " §7Try: profile allocations and review heap sizing.");
            foundEvidence = true;
        }
        if (system.heapPressure()) {
            lines.add("§eHeap pressure: §f" + format(system.heapFraction() * 100) + "% §7of max heap used."
                    + " §7Try: investigate memory growth and review the heap limit.");
            foundEvidence = true;
        }
        if (system.cpuPressure()) {
            lines.add("§ePossible CPU saturation: §f" + format(system.cpuFraction() * 100)
                    + "% §7of all processor cores used by the JVM."
                    + " §7Try: check other CPU-heavy tasks and the host's CPU allowance.");
            foundEvidence = true;
        }
        // if the lag already stopped the thread is just sleeping between ticks, ignore that
        boolean stillLagging = ticks > 0 && (double) ticks / sampleSeconds < incidentThreshold;
        if (system.mainThreadWaiting() && !system.gcPressure() && stillLagging) {
            lines.add("§ePossible blocking on the main thread: §7it was busy only §f"
                    + format(system.mainThreadFraction() * 100) + "% §7of the time while TPS was low."
                    + " §7Try: look for plugins doing disk, database or web calls on the main thread.");
            foundEvidence = true;
        }
        if (sampledChunkLoads >= minChunkLoadSamples) {
            lines.add("§ePossible chunk-loading pressure: §f~" + sampledChunkLoads * sampleRate
                    + " §7loads during sampling. Try: pre-generate busy worlds and check"
                    + " exploration, teleports, and view distance.");
            foundEvidence = true;
        }
        int shown = 0;
        for (ChunkHit hit : hits) {
            if (shown >= maxReportedHotspots) break;
            lines.add("§eBusy " + hit.dominant().description + " chunk §7near §f" + hit.key().world()
                    + " " + hit.x() + " " + hit.y() + " " + hit.z()
                    + " §8(~" + format(hit.eventsPerTick()) + " events/tick: " + hit.breakdown() + ")."
                    + " §7Try: inspect and slow or remove the machine there.");
            shown++;
            foundEvidence = true;
        }
        for (CompletableFuture<EntityHotspot> inspection : inspections) {
            if (shown >= maxReportedHotspots) break;
            EntityHotspot hotspot = inspection.getNow(null);
            if (hotspot == null) continue;
            lines.add("§ePossible " + hotspot.type() + " buildup §7near §f" + hotspot.world()
                    + " " + hotspot.x() + " " + hotspot.y() + " " + hotspot.z()
                    + " §8(~" + hotspot.count() + " non-player entities in chunk)."
                    + " §7Try: inspect the farm or item collection there.");
            shown++;
            foundEvidence = true;
        }
        if (!foundEvidence) lines.add("§7Cause not identified by lightweight checks."
                + " Plugin tasks, disk I/O, or other work may be involved.");
        lines.add(spark.isConnected()
                ? "§7For a CPU cause, run §f/spark profiler start --timeout 60§7 during the lag."
                : "§7Install spark for CPU profiling; TPS and location samples alone cannot identify every cause.");
        if (signalLimitReached) lines.add("§7Activity-site limit reached; hotspots are a partial sample of this incident.");
        if (ticks > 0) lines.add("§8Sampled " + ticks + " ticks in " + sampleSeconds + "s.");
        lines.add("§8Report captured: " + java.time.Instant.now());
        diagnosing = false;
        if (SchedulerUtil.FOLIA) {
            lines.add("§7Folia: global TPS may miss a slow region; profile the affected region during lag.");
        }
        lastReport = List.copyOf(lines);
        send(lines);
    }

    private void send(List<String> lines) {
        for (String line : lines) plugin.getLogger().warning(ChatColor.stripColor(line));
        SchedulerUtil.forEachPlayer(plugin, player -> {
            if (player.hasPermission("lag.alerts"))
                for (String line : lines) player.sendMessage(line);
        });
    }

    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    private static String format(double value) { return String.format(Locale.ROOT, "%.1f", value); }

    enum SignalKind {
        REDSTONE("redstone", "redstone"), HOPPER("hopper", "hopper"),
        PISTON("piston", "piston"), DISPENSER("dispenser", "dispenser");
        final String description;
        final String label;
        SignalKind(String description, String label) { this.description = description; this.label = label; }
    }

    record ChunkKey(String world, int x, int z) {}

    static final class ChunkActivity {
        private final LongAdder[] counts = new LongAdder[SignalKind.values().length];
        // last block seen, only used to point admins at the spot
        private volatile int lastX;
        private volatile int lastY;
        private volatile int lastZ;

        ChunkActivity() {
            for (int i = 0; i < counts.length; i++) counts[i] = new LongAdder();
        }

        void add(SignalKind kind, int x, int y, int z) {
            counts[kind.ordinal()].increment();
            lastX = x;
            lastY = y;
            lastZ = z;
        }

        ChunkHit snapshot(ChunkKey key, long ticks, int sampleRate) {
            long[] sampled = new long[counts.length];
            long total = 0;
            int dominant = 0;
            for (int i = 0; i < counts.length; i++) {
                sampled[i] = counts[i].sum();
                total += sampled[i];
                if (sampled[i] > sampled[dominant]) dominant = i;
            }
            return new ChunkHit(key, lastX, lastY, lastZ, total, (double) total * sampleRate / ticks,
                    SignalKind.values()[dominant], sampled, sampleRate, ticks);
        }
    }

    record ChunkHit(ChunkKey key, int x, int y, int z, long sampled, double eventsPerTick,
                    SignalKind dominant, long[] perKind, int sampleRate, long ticks) {
        String breakdown() {
            List<String> parts = new ArrayList<>();
            for (SignalKind kind : SignalKind.values()) {
                long count = perKind[kind.ordinal()];
                if (count > 0) parts.add(format((double) count * sampleRate / ticks) + " " + kind.label);
            }
            return String.join(", ", parts);
        }
    }

    private record ChunkRef(World world, int x, int z) {}
    private record EntityHotspot(String world, int x, int y, int z, int count, String type) {}
    private record Cell(int x, int y, int z) {}
    private static final class CellCount {
        private final Location location;
        private int count;
        private CellCount(Location location) { this.location = location; }
    }

    private static final class SparkTps {
        private Object provider;
        private Method tpsMethod;
        private Method pollMethod;
        private Object fiveSeconds;
        private long nextLookupAt;
        private boolean usedForLastSample;

        boolean isConnected() { return provider != null; }
        boolean usedForLastSample() { return usedForLastSample; }

        double pollOr(double fallback) {
            usedForLastSample = false;
            if (provider == null && System.currentTimeMillis() >= nextLookupAt) connect();
            if (provider == null) return fallback;
            try {
                Object statistic = tpsMethod.invoke(provider);
                if (statistic == null) return fallback;
                Object value = pollMethod.invoke(statistic, fiveSeconds);
                if (value instanceof Number number) {
                    double tps = number.doubleValue();
                    if (Double.isFinite(tps) && tps > 0 && tps <= 20.5) {
                        usedForLastSample = true;
                        return Math.min(20, tps);
                    }
                }
            } catch (ReflectiveOperationException | LinkageError exception) {
                provider = null;
                nextLookupAt = System.currentTimeMillis() + 60_000L;
            }
            return fallback;
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private void connect() {
            nextLookupAt = System.currentTimeMillis() + 60_000L;
            try {
                Class<?> api = Bukkit.getServicesManager().getKnownServices().stream()
                        .filter(type -> type.getName().equals("me.lucko.spark.api.Spark"))
                        .findFirst().orElse(null);
                if (api == null) return;
                RegisteredServiceProvider<?> registration =
                        Bukkit.getServicesManager().getRegistration((Class) api);
                if (registration == null) return;
                ClassLoader loader = api.getClassLoader();
                Class<?> windowType = Class.forName(
                        "me.lucko.spark.api.statistic.StatisticWindow$TicksPerSecond", false, loader);
                Class<?> statisticType = Class.forName(
                        "me.lucko.spark.api.statistic.types.DoubleStatistic", false, loader);
                Object window = null;
                for (Object candidate : windowType.getEnumConstants()) {
                    if (((Enum<?>) candidate).name().equals("SECONDS_5")) { window = candidate; break; }
                }
                if (window == null) return;
                tpsMethod = api.getMethod("tps");
                pollMethod = statisticType.getMethod("poll", windowType);
                fiveSeconds = window;
                provider = registration.getProvider();
            } catch (ReflectiveOperationException | LinkageError ignored) {
                provider = null;
            }
        }
    }
}
