package auction.bukkit;

import auction.core.PlayerAccess;
import auction.core.PlayerStore;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

/** The entity scheduler follows the player between regions, so the task always runs on the owning thread. */
final class FoliaPlayerAccess implements PlayerAccess {
    private final Plugin plugin;
    private final NamespacedKey marksKey;

    FoliaPlayerAccess(Plugin plugin, NamespacedKey marksKey) {
        this.plugin = plugin;
        this.marksKey = marksKey;
    }

    @Override
    public <T> T call(UUID id, Function<PlayerStore, T> task) throws PlayerGoneException, InterruptedException {
        Player player = Bukkit.getPlayer(id);
        if (player == null) {
            throw new PlayerGoneException();
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        Object scheduled = player.getScheduler().run(plugin, ignored -> {
            try {
                result.complete(task.apply(new BukkitPlayerStore(player, marksKey)));
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        }, () -> result.completeExceptionally(new PlayerGoneException()));
        if (scheduled == null) {
            throw new PlayerGoneException();
        }
        try {
            return result.get();
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case PlayerGoneException gone -> throw gone;
                case RuntimeException failure -> throw failure;
                case Error error -> throw error;
                default -> throw new IllegalStateException(e.getCause());
            }
        }
    }
}
