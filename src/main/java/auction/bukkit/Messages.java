package auction.bukkit;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Text from messages.yml, always read as UTF-8. Missing keys fall back to the file inside the jar. */
final class Messages {
    private final YamlConfiguration texts;

    private Messages(YamlConfiguration texts) {
        this.texts = texts;
    }

    static Messages load(JavaPlugin plugin) throws IOException {
        Path file = plugin.getDataPath().resolve("messages.yml");
        if (Files.notExists(file)) {
            plugin.saveResource("messages.yml", false);
        }
        YamlConfiguration texts;
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            texts = YamlConfiguration.loadConfiguration(reader);
        }
        try (InputStream in = Objects.requireNonNull(plugin.getResource("messages.yml"));
             Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            texts.setDefaults(YamlConfiguration.loadConfiguration(reader));
        }
        return new Messages(texts);
    }

    void send(Audience audience, String key, TagResolver... values) {
        audience.sendMessage(MiniMessage.miniMessage().deserialize(texts.getString(key, key), values));
    }
}
