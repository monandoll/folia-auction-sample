package auction.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Kills a real JVM in the middle of a trade, starts again and logs the player back in. */
class CrashTest {
    @TempDir
    Path folder;
    TestAuction auction;

    @BeforeEach
    void start() throws Exception {
        TestAuction.resetDatabase();
        auction = new TestAuction(folder);
    }

    @AfterEach
    void stop() throws Exception {
        try (TestAuction running = auction) {
            running.assertBooksBalance();
        }
    }

    @ParameterizedTest(name = "crash at {0}: listing {1}, buyer has {2}")
    @CsvSource({
            "purchase.beforeCommit, ACTIVE, 0, 0",
            "purchase.committed,    SOLD,   1, 0",
            "delivery.given,        SOLD,   1, 0",
            "delivery.saved,        SOLD,   1, 1",
    })
    void crashWhileBuying(String step, String status, int items, int deliveredAtFirstLogin) throws Exception {
        UUID seller = auction.newPlayer();
        long listing = auction.list(seller, "sword", 100);
        UUID buyer = UUID.randomUUID();

        crash(step, buyer, "buy", Long.toString(listing));

        List<String> expected = items == 1 ? List.of("sword") : List.of();
        assertEquals(expected, auction.login(buyer, 36).items());
        assertEquals(status, auction.status(listing));
        assertEquals(TestAuction.START - 100L * items, auction.repository.balance(buyer));
        assertEquals(TestAuction.START + 100L * items, auction.repository.balance(seller));
        assertEquals(deliveredAtFirstLogin, auction.deliveries("DELIVERED"));

        // More logins must not hand it out again.
        for (int i = 0; i < 2; i++) {
            auction.logout(buyer);
            assertEquals(expected, auction.login(buyer, 36).items());
        }
        assertEquals(items, auction.deliveries("DELIVERED"));
        assertEquals(0, auction.deliveries("PENDING"));
    }

    @ParameterizedTest(name = "crash at {0}: item is {1}")
    @CsvSource({
            "sell.prepared,  in the inventory",
            "sell.taken,     in the inventory",
            "sell.saved,     listed",
            "sell.activated, listed",
    })
    void crashWhileSelling(String step, String place) throws Exception {
        UUID seller = auction.newPlayer();
        auction.player(seller).put("sword");
        auction.logout(seller);

        crash(step, seller, "sell", "sword");

        for (int i = 0; i < 3; i++) {
            FakePlayer player = auction.login(seller, 36);
            boolean listed = place.equals("listed");
            assertEquals(listed ? List.of() : List.of("sword"), player.items());
            assertEquals(listed ? 1 : 0, auction.repository.activeListings(0, 10).size());
            assertEquals(0, auction.number("SELECT COUNT(*) FROM listings WHERE status = 'PREPARING'"));
            auction.logout(seller);
        }
    }

    private void crash(String step, UUID player, String action, String argument) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn",
                CrashWorker.class.getName(), folder.toString(), step, player.toString(), action, argument));
        Process process = new ProcessBuilder(command).inheritIO().start();
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "worker did not stop");
        assertEquals(CrashWorker.CRASHED, process.exitValue(), "worker did not reach " + step);
    }
}
