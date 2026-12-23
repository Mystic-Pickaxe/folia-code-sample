package me.mysticpickaxe.folia.arena;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

// temp file + rename, so a crash mid-save can't eat the old file
public final class AtomicYamlStore {
    private AtomicYamlStore() { }

    public static void save(File target, YamlConfiguration yaml) throws IOException {
        Files.createDirectories(target.toPath().getParent());
        File temporary = new File(target.getParentFile(), target.getName() + ".tmp");
        Files.writeString(temporary.toPath(), yaml.saveToString(), StandardCharsets.UTF_8);
        try {
            Files.move(temporary.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException exception) {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
