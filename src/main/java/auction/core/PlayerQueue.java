package auction.core;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Runs jobs off the tick threads: in order for one player, in parallel for different players. */
public final class PlayerQueue implements AutoCloseable {
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<UUID, CompletableFuture<?>> tails = new ConcurrentHashMap<>();

    public <T> CompletableFuture<T> submit(UUID player, Callable<T> job) {
        CompletableFuture<T> result = new CompletableFuture<>();
        tails.compute(player, (id, tail) -> {
            CompletableFuture<?> previous = tail == null ? CompletableFuture.completedFuture(null) : tail;
            previous.whenCompleteAsync((ignored, failure) -> run(job, result), workers);
            return result;
        });
        result.whenComplete((ignored, failure) -> tails.remove(player, result));
        return result;
    }

    private static <T> void run(Callable<T> job, CompletableFuture<T> result) {
        try {
            result.complete(job.call());
        } catch (Throwable e) {
            result.completeExceptionally(e);
        }
    }

    @Override
    public void close() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                // Safe to cut off: every step can be resumed from the database and the player file.
                workers.shutdownNow();
                workers.awaitTermination(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
