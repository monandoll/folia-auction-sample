package auction.core;

import java.util.UUID;
import java.util.function.Function;

public interface PlayerAccess {
    /** Runs the task on the thread that owns the player and waits for it. Never call this from a tick thread. */
    <T> T call(UUID player, Function<PlayerStore, T> task) throws PlayerGoneException, InterruptedException;

    /** The player is offline and the task did not run. */
    final class PlayerGoneException extends Exception {
        private static final long serialVersionUID = 1L;

        public PlayerGoneException() {
            super("Player is offline", null, false, false);
        }
    }
}
