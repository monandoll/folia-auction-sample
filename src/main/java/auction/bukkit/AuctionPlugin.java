package auction.bukkit;

import auction.core.AuctionRepository;
import auction.core.AuctionService;
import auction.core.CrashPoint;
import auction.core.Database;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class AuctionPlugin extends JavaPlugin implements Listener {
    private Database database;
    private AuctionService service;
    private NamespacedKey marksKey;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        FileConfiguration config = getConfig();
        marksKey = new NamespacedKey(this, "marks");
        AuctionService.Settings settings = new AuctionService.Settings(
                config.getLong("starting-balance"),
                config.getLong("max-price"),
                Duration.ofHours(config.getLong("listing-hours")));

        Messages messages;
        try {
            messages = Messages.load(this);
            database = new Database(config.getString("database.url"), config.getString("database.user"),
                    config.getString("database.password"), config.getInt("database.pool-size"));
            database.createSchema();
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Could not start the auction house", e);
        }

        service = new AuctionService(new AuctionRepository(database, CrashPoint.NONE),
                new FoliaPlayerAccess(this, marksKey), settings, CrashPoint.NONE, getLogger());

        PluginCommand command = Objects.requireNonNull(getCommand("ah"));
        command.setExecutor(new AuctionCommand(service, messages, settings.maxPrice(), getLogger()));
        command.setTabCompleter((sender, ignored, label, args) -> args.length == 1
                ? AuctionCommand.actions().stream().filter(action -> action.startsWith(args[0])).toList()
                : java.util.List.of());

        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getAsyncScheduler().runAtFixedRate(this, task -> expireOverdue(), 30, 30, TimeUnit.SECONDS);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        // Read the marks here, on the player's thread, while they still match the file on disk.
        Set<String> marks = new BukkitPlayerStore(event.getPlayer(), marksKey).marks();
        logFailure(service.login(event.getPlayer().getUniqueId(), marks), "Could not load auction data");
    }

    private void expireOverdue() {
        try {
            for (UUID seller : service.expireOverdue()) {
                logFailure(service.claim(seller), "Could not return an expired item");
            }
        } catch (SQLException e) {
            getLogger().log(Level.SEVERE, "Could not close overdue listings", e);
        }
    }

    private void logFailure(java.util.concurrent.CompletableFuture<?> future, String message) {
        future.exceptionally(failure -> {
            getLogger().log(Level.SEVERE, message, failure);
            return null;
        });
    }

    @Override
    public void onDisable() {
        if (service != null) {
            service.close();
        }
        if (database != null) {
            database.close();
        }
    }
}
