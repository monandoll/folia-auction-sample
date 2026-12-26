package auction.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The connection dies during COMMIT, so the plugin cannot know the outcome without checking. */
class LostConnectionTest {
    @TempDir
    Path folder;
    LossyProxy proxy;
    TestAuction auction;
    LossyProxy.Loss loss;
    UUID buyer;
    long listing;

    @BeforeEach
    void start() throws Exception {
        TestAuction.resetDatabase();
        URI address = URI.create(TestAuction.URL.substring("jdbc:".length()));
        proxy = new LossyProxy(address.getHost(), address.getPort());
        String url = "jdbc:mariadb://127.0.0.1:" + proxy.port() + address.getPath();
        auction = new TestAuction(folder, url, step -> {
            if (step.equals("purchase.beforeCommit")) {
                proxy.next.set(loss);
            }
        });
        listing = auction.list(auction.newPlayer(), "sword", 100);
        buyer = auction.newPlayer();
    }

    @AfterEach
    void stop() throws Exception {
        try (LossyProxy link = proxy; TestAuction running = auction) {
            assertTrue(link.affectedRequest.contains("COMMIT"), "cut the wrong request: " + link.affectedRequest);
            running.assertBooksBalance();
        }
    }

    @Test
    void committedButTheAnswerWasLost() throws Exception {
        loss = LossyProxy.Loss.ANSWER;

        assertInstanceOf(PurchaseResult.Bought.class, auction.service.buy(buyer, listing).join().result());

        assertEquals(TestAuction.START - 100, auction.repository.balance(buyer));
        assertEquals(List.of("sword"), auction.player(buyer).items());
    }

    @Test
    void commitNeverArrived() throws Exception {
        loss = LossyProxy.Loss.REQUEST;

        assertThrows(CompletionException.class, () -> auction.service.buy(buyer, listing).join());

        assertEquals("ACTIVE", auction.status(listing));
        assertEquals(TestAuction.START, auction.repository.balance(buyer));
        assertEquals(List.of(), auction.player(buyer).items());
    }
}
