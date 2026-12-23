package me.mysticpickaxe.folia.arena;

import org.bukkit.configuration.ConfigurationSection;

import java.util.List;

public record ArenaResetOptions(boolean clearDrops, boolean clearProjectiles,
        List<String> commands, List<String> playerCommands) {

    public static ArenaResetOptions read(ConfigurationSection config, String arena) {
        String base = "arena-cleaner.";
        String override = base + "arenas." + arena + ".";
        return new ArenaResetOptions(
                config.getBoolean(key(config, base, override, "clear-drops"), true),
                config.getBoolean(key(config, base, override, "clear-projectiles"), true),
                List.copyOf(config.getStringList(key(config, base, override, "on-complete-commands"))),
                List.copyOf(config.getStringList(key(config, base, override, "on-complete-player-commands"))));
    }

    private static String key(ConfigurationSection config, String base, String override, String option) {
        return config.contains(override + option) ? override + option : base + option;
    }
}
