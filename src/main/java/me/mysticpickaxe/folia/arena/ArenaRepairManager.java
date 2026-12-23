package me.mysticpickaxe.folia.arena;

import me.mysticpickaxe.folia.scheduler.SchedulerUtil;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.Bukkit;
import org.bukkit.DyeColor;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.block.Sign;
import org.bukkit.block.Skull;
import org.bukkit.block.sign.Side;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Item;
import org.bukkit.entity.Projectile;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class ArenaRepairManager {
    private static final Pattern NAME = Pattern.compile("[a-z0-9_-]{1,32}");
    private final JavaPlugin plugin;
    private final File directory;
    private final File metadataFile;
    private final Map<UUID, Selection> selections = new ConcurrentHashMap<>();
    private final Map<String, Arena> arenas = new ConcurrentHashMap<>();
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    public ArenaRepairManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.directory = new File(plugin.getDataFolder(), "data/arenas");
        this.metadataFile = new File(directory, "arenas.yml");
        loadMetadata();
        SchedulerUtil.runTimer(plugin, this::checkAutomaticResets, 20L * 20, 20L * 20);
    }

    public static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    public void select(UUID player, int point, Location location) {
        Selection selection = selections.computeIfAbsent(player, ignored -> new Selection());
        if (point == 1) selection.first = location.clone();
        else selection.second = location.clone();
    }

    public Bounds selected(UUID player) {
        Selection selection = selections.get(player);
        if (selection == null || selection.first == null || selection.second == null
                || selection.first.getWorld() != selection.second.getWorld()) return null;
        return Bounds.from(selection.first, selection.second);
    }

    public List<String> names() {
        return arenas.keySet().stream().sorted().toList();
    }

    public String details(String name) {
        Arena arena = arenas.get(name);
        if (arena == null) return null;
        return "§f" + name + " §7in §f" + arena.bounds.world + " §8| §7"
                + arena.bounds.volume() + " blocks §8| §7auto: §f"
                + (arena.interval == 0L ? "off" : arena.interval / 1_000L + "s");
    }

    public boolean configure(String name, String option, Object value) {
        if (!arenas.containsKey(name) || busy.contains(name)) return false;
        plugin.getConfig().set("arena-cleaner.arenas." + name + "." + option, value);
        plugin.saveConfig();
        return true;
    }

    public List<String> completionCommands(String name, boolean perPlayer) {
        ArenaResetOptions options = ArenaResetOptions.read(plugin.getConfig(), name);
        return perPlayer ? options.playerCommands() : options.commands();
    }

    private void clearEntities(Bounds bounds, World world, int[] chunk, ArenaResetOptions options) {
        if (!options.clearDrops() && !options.clearProjectiles()) return;
        for (org.bukkit.entity.Entity entity : world.getChunkAt(chunk[0], chunk[1]).getEntities()) {
            if (((options.clearDrops() && entity instanceof Item)
                    || (options.clearProjectiles() && entity instanceof Projectile))
                    && bounds.contains(entity.getLocation())) entity.remove();
        }
    }

    private void finishReset(String name, ArenaResetOptions options, boolean success,
            String message, Consumer<String> complete) {
        if (!success || (options.commands().isEmpty() && options.playerCommands().isEmpty())) {
            busy.remove(name);
            complete.accept(message);
            return;
        }
        Map<UUID, String> players = new ConcurrentHashMap<>();
        Arena arena = arenas.get(name);
        World world = arena == null ? null : Bukkit.getWorld(arena.bounds.world);
        CompletableFuture<Void> collected;
        if (options.playerCommands().isEmpty()) collected = CompletableFuture.completedFuture(null);
        else if (world == null) collected = CompletableFuture.failedFuture(new IllegalStateException("Arena world is not loaded"));
        else collected = runChunks(arena.bounds, world, chunk -> {
            for (org.bukkit.entity.Entity entity : world.getChunkAt(chunk[0], chunk[1]).getEntities()) {
                if (entity instanceof org.bukkit.entity.Player player && arena.bounds.contains(player.getLocation()))
                    players.put(player.getUniqueId(), player.getName());
            }
        });
        collected.whenComplete((ignored, failure) -> SchedulerUtil.run(plugin, () -> {
            boolean commandsSucceeded = true;
            try {
                if (failure != null) {
                    complete.accept(message + " §eCompletion actions skipped: " + failure.getMessage());
                    return;
                }
                // players were collected above because these commands might teleport them out
                for (String command : options.commands())
                    commandsSucceeded &= dispatchCompletionCommand(name, command);
                for (var player : players.entrySet()) for (String command : options.playerCommands())
                    commandsSucceeded &= dispatchCompletionCommand(name, command
                            .replace("{player}", player.getValue()).replace("{uuid}", player.getKey().toString()));
            } finally {
                busy.remove(name);
            }
            complete.accept(message + (commandsSucceeded ? "" : " §eSome completion commands failed; check the console."));
        }));
    }

    private boolean dispatchCompletionCommand(String name, String command) {
        String expanded = command.replace("{arena}", name).trim();
        if (expanded.startsWith("/")) expanded = expanded.substring(1);
        if (expanded.isBlank()) return true;
        try {
            if (Bukkit.dispatchCommand(Bukkit.getConsoleSender(), expanded)) return true;
        } catch (Exception exception) {
            plugin.getLogger().warning("Arena completion command failed for " + name + ": " + exception.getMessage());
            return false;
        }
        plugin.getLogger().warning("Arena completion command was not handled for " + name + ": " + expanded);
        return false;
    }

    public void capture(String name, Bounds bounds, Consumer<String> complete) {
        if (!validName(name) || arenas.containsKey(name) || !busy.add(name)) {
            complete.accept("§cArena name is invalid, already saved, or busy.");
            return;
        }
        int maximum = Math.max(1, plugin.getConfig().getInt("arena-cleaner.max-blocks", 65536));
        if (bounds.volume() > maximum) {
            busy.remove(name);
            complete.accept("§cSelection has " + bounds.volume() + " blocks; limit is " + maximum + ".");
            return;
        }
        World world = Bukkit.getWorld(bounds.world);
        if (world == null) {
            busy.remove(name);
            complete.accept("§cThe selected world is not loaded.");
            return;
        }
        String[] blocks = new String[(int) bounds.volume()];
        Map<Integer, YamlConfiguration> tiles = new ConcurrentHashMap<>();
        runChunks(bounds, world, chunk -> {
            forEachBlock(bounds, chunk[0], chunk[1], (block, index) -> {
                blocks[index] = block.getBlockData().getAsString();
                YamlConfiguration tile = captureTile(block.getState());
                if (tile != null) tiles.put(index, tile);
            });
        }).whenComplete((ignored, failure) -> {
            if (failure != null) {
                busy.remove(name);
                complete.accept("§cCapture failed: " + failure.getCause());
                return;
            }
            SchedulerUtil.runAsync(plugin, () -> {
                try {
                    YamlConfiguration yaml = new YamlConfiguration();
                    yaml.set("format", 1);
                    yaml.set("world", bounds.world);
                    yaml.set("blocks", Arrays.asList(blocks));
                    for (var entry : tiles.entrySet()) {
                        yaml.set("tiles." + entry.getKey(), entry.getValue().saveToString());
                    }
                    writeCompressed(snapshotFile(name), yaml.saveToString());
                    Arena arena = new Arena(bounds);
                    arenas.put(name, arena);
                    saveMetadata();
                    complete.accept("§aSaved arena §f" + name + "§a (" + bounds.volume() + " blocks).");
                } catch (Exception exception) {
                    complete.accept("§cCould not save arena: " + exception.getMessage());
                } finally {
                    busy.remove(name);
                }
            });
        });
    }

    public void repair(String name, Consumer<String> complete) {
        Arena arena = arenas.get(name);
        if (arena == null || !busy.add(name)) {
            complete.accept("§cArena is missing or already busy.");
            return;
        }
        final ArenaResetOptions options;
        try {
            options = ArenaResetOptions.read(plugin.getConfig(), name);
        } catch (IllegalArgumentException exception) {
            busy.remove(name);
            complete.accept("§cInvalid arena reset configuration: " + exception.getMessage());
            return;
        }
        SchedulerUtil.runAsync(plugin, () -> {
            try {
                YamlConfiguration yaml = readCompressed(snapshotFile(name));
                List<String> blocks = yaml.getStringList("blocks");
                Bounds bounds = arena.bounds;
                if (blocks.size() != bounds.volume() || yaml.getInt("format") != 1) {
                    throw new IOException("Snapshot format or size does not match arena metadata");
                }
                Map<Integer, YamlConfiguration> tiles = new ConcurrentHashMap<>();
                ConfigurationSection savedTiles = yaml.getConfigurationSection("tiles");
                if (savedTiles != null) for (String key : savedTiles.getKeys(false)) {
                    YamlConfiguration tile = new YamlConfiguration();
                    tile.loadFromString(savedTiles.getString(key, ""));
                    tiles.put(Integer.parseInt(key), tile);
                }
                World world = Bukkit.getWorld(bounds.world);
                if (world == null) throw new IOException("World " + bounds.world + " is not loaded");
                AtomicInteger skipped = new AtomicInteger();
                runChunks(bounds, world, chunk -> {
                    forEachBlock(bounds, chunk[0], chunk[1], (block, index) -> {
                        try {
                            block.setBlockData(Bukkit.createBlockData(blocks.get(index)), false);
                        } catch (IllegalArgumentException exception) {
                            skipped.incrementAndGet();
                            plugin.getLogger().warning("Could not restore block " + index + " in " + name);
                        }
                    });
                    // second pass, signs and chests need their block placed first
                    forEachBlock(bounds, chunk[0], chunk[1], (block, index) -> {
                        ConfigurationSection tile = tiles.get(index);
                        if (tile != null) restoreTile(block.getState(), tile);
                    });
                    clearEntities(bounds, world, chunk, options);
                }).whenComplete((ignored, failure) -> {
                    finishReset(name, options, failure == null && skipped.get() == 0, failure == null
                            ? (skipped.get() == 0 ? "§aRepaired arena §f" + name + "§a."
                                    : "§eArena §f" + name + "§e restored with " + skipped.get() + " unsupported blocks skipped. Check the console.")
                            : "§cArena repair failed: " + failure.getCause(), complete);
                });
            } catch (Exception exception) {
                busy.remove(name);
                complete.accept("§cArena repair failed: " + exception.getMessage());
            }
        });
    }

    public boolean setAutomatic(String name, long interval) {
        Arena arena = arenas.get(name);
        if (arena == null) return false;
        arena.interval = interval;
        arena.nextReset = interval == 0L ? 0L : System.currentTimeMillis() + interval;
        saveMetadata();
        return true;
    }

    public boolean remove(String name) {
        if (busy.contains(name)) return false;
        Arena removed = arenas.remove(name);
        if (removed == null) return false;
        saveMetadata();
        try {
            Files.deleteIfExists(snapshotFile(name).toPath());
        } catch (IOException exception) {
            plugin.getLogger().warning("Could not delete old arena snapshot " + name);
        }
        return true;
    }

    private void checkAutomaticResets() {
        if (!plugin.getConfig().getBoolean("arena-cleaner.enabled", true)) return;
        long now = System.currentTimeMillis();
        for (var entry : arenas.entrySet()) {
            Arena arena = entry.getValue();
            if (arena.interval == 0L || arena.nextReset > now || busy.contains(entry.getKey())) continue;
            arena.nextReset = now + arena.interval;
            saveMetadata();
            repair(entry.getKey(), result -> plugin.getLogger().info(result.replaceAll("§.", "")));
        }
    }

    // one task per chunk, an arena can sit across more than one region
    private CompletableFuture<Void> runChunks(Bounds bounds, World world, Consumer<int[]> operation) {
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int cx = bounds.minX >> 4; cx <= bounds.maxX >> 4; cx++) {
            for (int cz = bounds.minZ >> 4; cz <= bounds.maxZ >> 4; cz++) {
                int chunkX = cx;
                int chunkZ = cz;
                CompletableFuture<Void> future = new CompletableFuture<>();
                futures.add(future);
                Location anchor = new Location(world, (cx << 4) + 8, bounds.minY, (cz << 4) + 8);
                SchedulerUtil.runAt(plugin, anchor, () -> {
                    try {
                        world.getChunkAt(chunkX, chunkZ);
                        operation.accept(new int[] {chunkX, chunkZ});
                        future.complete(null);
                    } catch (Throwable failure) {
                        future.completeExceptionally(failure);
                    }
                });
            }
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    private void forEachBlock(Bounds bounds, int cx, int cz, BlockAction action) {
        World world = Bukkit.getWorld(bounds.world);
        if (world == null) throw new IllegalStateException("Arena world unloaded");
        for (int x = Math.max(bounds.minX, cx << 4); x <= Math.min(bounds.maxX, (cx << 4) + 15); x++) {
            for (int z = Math.max(bounds.minZ, cz << 4); z <= Math.min(bounds.maxZ, (cz << 4) + 15); z++) {
                for (int y = bounds.minY; y <= bounds.maxY; y++) {
                    int index = bounds.index(x, y, z);
                    action.accept(world.getBlockAt(x, y, z), index);
                }
            }
        }
    }

    private static YamlConfiguration captureTile(BlockState state) {
        YamlConfiguration tile = new YamlConfiguration();
        if (state instanceof Container container) {
            tile.set("type", "container");
            tile.set("items", Arrays.asList(container.getSnapshotInventory().getContents()));
        } else if (state instanceof Sign sign) {
            tile.set("type", "sign");
            for (Side side : Side.values()) {
                String base = side.name().toLowerCase() + ".";
                tile.set(base + "lines", Arrays.asList(sign.getSide(side).getLines()));
                tile.set(base + "color", sign.getSide(side).getColor().name());
                tile.set(base + "glowing", sign.getSide(side).isGlowingText());
            }
            tile.set("waxed", sign.isWaxed());
        } else if (state instanceof Skull skull) {
            PlayerProfile profile = skull.getPlayerProfile();
            if (profile == null) return null;
            tile.set("type", "skull");
            tile.set("name", profile.getName());
            for (ProfileProperty property : profile.getProperties()) {
                if (property.getName().equals("textures")) {
                    tile.set("value", property.getValue());
                    tile.set("signature", property.getSignature());
                }
            }
        } else if (state instanceof CreatureSpawner spawner) {
            if (spawner.getSpawnedType() == null) return null;
            tile.set("type", "spawner");
            tile.set("entity", spawner.getSpawnedType().name());
        } else return null;
        return tile;
    }

    private static void restoreTile(BlockState state, ConfigurationSection tile) {
        String type = tile.getString("type", "");
        if (type.equals("container") && state instanceof Container container) {
            List<?> saved = tile.getList("items", List.of());
            ItemStack[] items = new ItemStack[container.getSnapshotInventory().getSize()];
            for (int i = 0; i < Math.min(items.length, saved.size()); i++) {
                if (saved.get(i) instanceof ItemStack item) items[i] = item;
            }
            container.getSnapshotInventory().setContents(items);
        } else if (type.equals("sign") && state instanceof Sign sign) {
            for (Side side : Side.values()) {
                String base = side.name().toLowerCase() + ".";
                List<String> lines = tile.getStringList(base + "lines");
                for (int i = 0; i < Math.min(4, lines.size()); i++) sign.getSide(side).setLine(i, lines.get(i));
                try {
                    sign.getSide(side).setColor(DyeColor.valueOf(tile.getString(base + "color", "BLACK")));
                } catch (IllegalArgumentException ignored) { }
                sign.getSide(side).setGlowingText(tile.getBoolean(base + "glowing"));
            }
            sign.setWaxed(tile.getBoolean("waxed"));
        } else if (type.equals("skull") && state instanceof Skull skull) {
            String name = tile.getString("name");
            String value = tile.getString("value");
            if (name != null || value != null) {
                PlayerProfile profile = Bukkit.createProfile(UUID.randomUUID(), name);
                if (value != null) profile.setProperty(new ProfileProperty("textures", value, tile.getString("signature")));
                skull.setPlayerProfile(profile);
            }
        } else if (type.equals("spawner") && state instanceof CreatureSpawner spawner) {
            try {
                spawner.setSpawnedType(org.bukkit.entity.EntityType.valueOf(tile.getString("entity", "PIG")));
            } catch (IllegalArgumentException ignored) { }
        }
        state.update(true, false);
    }

    private File snapshotFile(String name) {
        return new File(directory, name + ".yml.gz");
    }

    private static void writeCompressed(File destination, String data) throws IOException {
        Files.createDirectories(destination.toPath().getParent());
        File temporary = new File(destination.getParentFile(), destination.getName() + ".tmp");
        try (var stream = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(temporary.toPath())), StandardCharsets.UTF_8)) {
            stream.write(data);
        }
        try {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException exception) {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static YamlConfiguration readCompressed(File source) throws IOException, InvalidConfigurationException {
        if (!source.isFile()) throw new IOException("Snapshot file is missing");
        StringBuilder data = new StringBuilder();
        try (var reader = new InputStreamReader(new GZIPInputStream(Files.newInputStream(source.toPath())), StandardCharsets.UTF_8)) {
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) >= 0) data.append(buffer, 0, count);
        }
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString(data.toString());
        return yaml;
    }

    private synchronized void saveMetadata() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (var entry : arenas.entrySet()) {
            String base = "arenas." + entry.getKey() + ".";
            Arena arena = entry.getValue();
            yaml.set(base + "world", arena.bounds.world);
            yaml.set(base + "min", List.of(arena.bounds.minX, arena.bounds.minY, arena.bounds.minZ));
            yaml.set(base + "max", List.of(arena.bounds.maxX, arena.bounds.maxY, arena.bounds.maxZ));
            yaml.set(base + "interval", arena.interval);
            yaml.set(base + "next-reset", arena.nextReset);
        }
        try {
            AtomicYamlStore.save(metadataFile, yaml);
        } catch (IOException exception) {
            plugin.getLogger().severe("Could not save arena metadata: " + exception.getMessage());
        }
    }

    private void loadMetadata() {
        if (!metadataFile.isFile()) return;
        ConfigurationSection root = YamlConfiguration.loadConfiguration(metadataFile).getConfigurationSection("arenas");
        if (root == null) return;
        for (String name : root.getKeys(false)) {
            if (!validName(name)) continue;
            ConfigurationSection entry = root.getConfigurationSection(name);
            if (entry == null) continue;
            if (!snapshotFile(name).isFile()) continue;
            List<Integer> min = entry.getIntegerList("min");
            List<Integer> max = entry.getIntegerList("max");
            if (min.size() != 3 || max.size() != 3 || entry.getString("world") == null) continue;
            Bounds bounds = new Bounds(entry.getString("world"), min.get(0), min.get(1), min.get(2), max.get(0), max.get(1), max.get(2));
            Arena arena = new Arena(bounds);
            arena.interval = Math.max(0L, entry.getLong("interval"));
            arena.nextReset = entry.getLong("next-reset");
            arenas.put(name, arena);
        }
    }

    private static final class Selection {
        private Location first;
        private Location second;
    }

    private static final class Arena {
        private final Bounds bounds;
        private volatile long interval;
        private volatile long nextReset;

        private Arena(Bounds bounds) { this.bounds = bounds; }
    }

    @FunctionalInterface
    private interface BlockAction { void accept(Block block, int index); }

    public record Bounds(String world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public static Bounds from(Location first, Location second) {
            return new Bounds(first.getWorld().getName(),
                    Math.min(first.getBlockX(), second.getBlockX()), Math.min(first.getBlockY(), second.getBlockY()), Math.min(first.getBlockZ(), second.getBlockZ()),
                    Math.max(first.getBlockX(), second.getBlockX()), Math.max(first.getBlockY(), second.getBlockY()), Math.max(first.getBlockZ(), second.getBlockZ()));
        }

        public long volume() {
            return ((long) maxX - minX + 1L) * ((long) maxY - minY + 1L) * ((long) maxZ - minZ + 1L);
        }

        public int index(int x, int y, int z) {
            return (int) ((((long) x - minX) * (maxZ - minZ + 1L) + z - minZ) * (maxY - minY + 1L) + y - minY);
        }

        public boolean contains(Location location) {
            return location.getWorld() != null && location.getWorld().getName().equals(world)
                    && location.getX() >= minX && location.getX() < maxX + 1.0
                    && location.getY() >= minY && location.getY() < maxY + 1.0
                    && location.getZ() >= minZ && location.getZ() < maxZ + 1.0;
        }
    }
}
