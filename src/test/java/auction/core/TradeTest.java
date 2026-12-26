package auction.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradeTest {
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

    @Test
    void fiftyBuyersButOnlyOneGetsTheItem() throws Exception {
        long listing = auction.list(auction.newPlayer(), "sword", 100);
        List<UUID> buyers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            buyers.add(auction.newPlayer());
        }

        List<CompletableFuture<AuctionService.Purchase>> attempts = buyers.stream()
                .map(buyer -> auction.service.buy(buyer, listing)).toList();

        long bought = attempts.stream().filter(a -> a.join().result() instanceof PurchaseResult.Bought).count();
        long refused = attempts.stream().filter(a -> a.join().result() instanceof PurchaseResult.NotAvailable).count();
        assertEquals(1, bought);
        assertEquals(49, refused);
        assertEquals(1, buyers.stream().filter(b -> auction.player(b).items().contains("sword")).count());
        assertEquals(1, auction.number("SELECT COUNT(*) FROM deliveries"));
    }

    @Test
    void notEnoughMoneyChangesNothing() throws Exception {
        long listing = auction.list(auction.newPlayer(), "sword", TestAuction.START + 1);
        UUID buyer = auction.newPlayer();

        assertInstanceOf(PurchaseResult.InsufficientFunds.class, auction.service.buy(buyer, listing).join().result());

        assertEquals("ACTIVE", auction.status(listing));
        assertEquals(TestAuction.START, auction.repository.balance(buyer));
        assertEquals(List.of(), auction.player(buyer).items());
    }

    @RepeatedTest(20)
    void moneyForOneOfTwoListingsBuysOnlyOne() throws Exception {
        UUID seller = auction.newPlayer();
        long first = auction.list(seller, "sword", 600);
        long second = auction.list(seller, "bow", 600);
        UUID buyer = auction.newPlayer();

        // Goes around the per-player queue on purpose. The database alone has to stop this.
        List<PurchaseResult> results = race(
                () -> auction.repository.purchase(buyer, first, UUID.randomUUID()),
                () -> auction.repository.purchase(buyer, second, UUID.randomUUID()));

        assertEquals(1, results.stream().filter(PurchaseResult.Bought.class::isInstance).count());
        assertEquals(1, results.stream().filter(PurchaseResult.InsufficientFunds.class::isInstance).count());
        assertEquals(400, auction.repository.balance(buyer));
    }

    @RepeatedTest(20)
    void twoPlayersBuyFromEachOther() throws Exception {
        UUID a = auction.newPlayer();
        UUID b = auction.newPlayer();
        long fromA = auction.list(a, "sword", 100);
        long fromB = auction.list(b, "bow", 250);

        List<PurchaseResult> results = race(
                () -> auction.repository.purchase(a, fromB, UUID.randomUUID()),
                () -> auction.repository.purchase(b, fromA, UUID.randomUUID()));

        assertTrue(results.stream().allMatch(PurchaseResult.Bought.class::isInstance));
        assertEquals(850, auction.repository.balance(a));
        assertEquals(1150, auction.repository.balance(b));
    }

    @RepeatedTest(20)
    void buyingAndCancellingAtTheSameTime() throws Exception {
        UUID seller = auction.newPlayer();
        UUID buyer = auction.newPlayer();
        long listing = auction.list(seller, "sword", 100);

        race(() -> auction.service.buy(buyer, listing).join(),
                () -> auction.service.cancel(seller, listing).join());

        assertExactlyOneHas("sword", seller, buyer);
    }

    @RepeatedTest(20)
    void buyingWhileTheListingExpires() throws Exception {
        UUID seller = auction.newPlayer();
        UUID buyer = auction.newPlayer();
        long listing = auction.list(seller, "sword", 100);
        auction.execute("UPDATE listings SET expires_at = UTC_TIMESTAMP(3) + INTERVAL 5000 MICROSECOND WHERE id = "
                + listing);

        race(() -> auction.service.buy(buyer, listing).join(), () -> {
            while (auction.status(listing).equals("ACTIVE")) {
                auction.service.expireOverdue();
            }
            return null;
        });
        auction.service.claim(seller).join();

        assertExactlyOneHas("sword", seller, buyer);
    }

    @Test
    void cannotBuyOwnListing() throws Exception {
        UUID seller = auction.newPlayer();
        long listing = auction.list(seller, "sword", 100);

        assertInstanceOf(PurchaseResult.OwnListing.class, auction.service.buy(seller, listing).join().result());
        assertEquals("ACTIVE", auction.status(listing));
    }

    @Test
    void onlyTheSellerCanCancel() throws Exception {
        long listing = auction.list(auction.newPlayer(), "sword", 100);

        assertTrue(auction.service.cancel(auction.newPlayer(), listing).join().isEmpty());
        assertEquals("ACTIVE", auction.status(listing));
    }

    @Test
    void itemSwappedBeforeItWasTaken() throws Exception {
        UUID seller = auction.newPlayer();
        auction.player(seller).put("dirt");

        assertTrue(auction.service.sell(seller, TestAuction.bytes("sword"), 100).join().isEmpty());

        assertEquals(List.of("dirt"), auction.player(seller).items());
        assertEquals(0, auction.number("SELECT COUNT(*) FROM listings WHERE status IN ('PREPARING', 'ACTIVE')"));
    }

    @Test
    void fullInventoryKeepsTheItemWaiting() throws Exception {
        long listing = auction.list(auction.newPlayer(), "sword", 100);
        UUID buyer = UUID.randomUUID();
        FakePlayer player = auction.login(buyer, 1);
        player.put("dirt");

        assertEquals(new AuctionService.Handover(0, 1), auction.service.buy(buyer, listing).join().handover());
        assertEquals(List.of("dirt"), player.items());

        player.drop("dirt");
        assertEquals(new AuctionService.Handover(1, 0), auction.service.claim(buyer).join());
        assertEquals(AuctionService.Handover.NOTHING, auction.service.claim(buyer).join());
        assertEquals(List.of("sword"), player.items());
    }

    @Test
    void buyerWhoLeftGetsTheItemAtTheNextLogin() throws Exception {
        long listing = auction.list(auction.newPlayer(), "sword", 100);
        UUID buyer = auction.newPlayer();
        auction.logout(buyer);

        auction.service.buy(buyer, listing).join();
        assertEquals(1, auction.deliveries("PENDING"));

        assertEquals(List.of("sword"), auction.login(buyer, 36).items());
        auction.logout(buyer);
        FakePlayer player = auction.login(buyer, 36);
        assertEquals(List.of("sword"), player.items());
        assertEquals(1, auction.deliveries("DELIVERED"));

        // Only now is the mark no longer needed.
        assertEquals(1, player.marks().size());
        auction.logout(buyer);
        assertEquals(0, auction.login(buyer, 36).marks().size());
    }

    @Test
    void randomTradesNeverLoseOrCopyAnItem() throws Exception {
        int playerCount = 8;
        int itemsEach = 15;
        List<UUID> players = new ArrayList<>();
        List<String> allItems = new ArrayList<>();
        for (int p = 0; p < playerCount; p++) {
            UUID id = UUID.randomUUID();
            FakePlayer player = auction.login(id, 1_000);
            for (int i = 0; i < itemsEach; i++) {
                String item = "item-" + p + "-" + i;
                player.put(item);
                allItems.add(item);
            }
            players.add(id);
        }

        List<Callable<Void>> scripts = new ArrayList<>();
        for (int p = 0; p < playerCount; p++) {
            UUID id = players.get(p);
            Random random = new Random(p);
            scripts.add(() -> {
                for (int step = 0; step < 120; step++) {
                    List<String> owned = auction.player(id).items();
                    List<Listing> listings = auction.service.browse(id, 0, 50).join();
                    if (random.nextInt(3) == 0 && !owned.isEmpty()) {
                        String item = owned.get(random.nextInt(owned.size()));
                        auction.service.sell(id, TestAuction.bytes(item), 1 + random.nextInt(300)).join();
                    } else if (!listings.isEmpty()) {
                        // Near the front, so that players fight over the same listings.
                        Listing listing = listings.get(random.nextInt(Math.min(4, listings.size())));
                        if (listing.seller().equals(id)) {
                            auction.service.cancel(id, listing.id()).join();
                        } else {
                            auction.service.buy(id, listing.id()).join();
                        }
                    }
                }
                return null;
            });
        }
        race(scripts);

        List<String> found = new ArrayList<>();
        for (UUID id : players) {
            found.addAll(auction.player(id).items());
        }
        for (Listing listing : auction.repository.activeListings(0, 1_000)) {
            found.add(new String(listing.item(), java.nio.charset.StandardCharsets.UTF_8));
        }
        Collections.sort(allItems);
        Collections.sort(found);
        assertEquals(allItems, found);
        assertTrue(auction.number("SELECT COUNT(*) FROM listings WHERE status = 'SOLD'") > 20, "too few sales");
    }

    private void assertExactlyOneHas(String item, UUID a, UUID b) throws Exception {
        long owners = List.of(a, b).stream().filter(id -> auction.player(id).items().contains(item)).count();
        assertEquals(1, owners);
        assertEquals(1, auction.number("SELECT COUNT(*) FROM deliveries"));
    }

    private static <T> List<T> race(Callable<? extends T> first, Callable<? extends T> second) throws Exception {
        return race(List.of(first, second));
    }

    private static <T> List<T> race(List<? extends Callable<? extends T>> jobs) throws Exception {
        CyclicBarrier start = new CyclicBarrier(jobs.size());
        List<T> results = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(jobs.size())) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<? extends T> job : jobs) {
                futures.add(threads.submit(() -> {
                    start.await();
                    return job.call();
                }));
            }
            for (Future<T> future : futures) {
                results.add(future.get());
            }
        }
        return results;
    }
}
