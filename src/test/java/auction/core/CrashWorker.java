package auction.core;

import java.nio.file.Path;
import java.util.UUID;

/** Runs one action in its own JVM and dies at the given step, without shutdown hooks or cleanup. */
final class CrashWorker {
    static final int CRASHED = 86;

    private CrashWorker() {
    }

    public static void main(String[] args) {
        Path folder = Path.of(args[0]);
        String crashStep = args[1];
        UUID player = UUID.fromString(args[2]);
        String action = args[3];

        TestAuction auction = new TestAuction(folder, TestAuction.URL, step -> {
            if (step.equals(crashStep)) {
                Runtime.getRuntime().halt(CRASHED);
            }
        });
        auction.login(player, 36);
        switch (action) {
            case "buy" -> auction.service.buy(player, Long.parseLong(args[4])).join();
            case "sell" -> auction.service.sell(player, TestAuction.bytes(args[4]), 100).join();
            default -> throw new IllegalArgumentException(action);
        }
        Runtime.getRuntime().halt(0);
    }
}
