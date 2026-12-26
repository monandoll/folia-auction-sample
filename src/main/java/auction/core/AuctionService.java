package auction.core;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Connects the database with player inventories. The database decides who owns what. Marks in the player file show
 * which inventory changes reached the disk.
 */
public final class AuctionService implements AutoCloseable {
    public record Settings(long startingBalance, long maxPrice, Duration listingDuration) {
    }

    /** How many items were handed over, and how many still wait for the player. */
    public record Handover(int given, int waiting) {
        static final Handover NOTHING = new Handover(0, 0);
    }

    public record Purchase(PurchaseResult result, Handover handover) {
    }

    private final AuctionRepository repository;
    private final PlayerAccess players;
    private final Settings settings;
    private final CrashPoint crash;
    private final Logger logger;
    private final PlayerQueue queue = new PlayerQueue();

    public AuctionService(AuctionRepository repository, PlayerAccess players, Settings settings, CrashPoint crash,
                          Logger logger) {
        this.repository = repository;
        this.players = players;
        this.settings = settings;
        this.crash = crash;
        this.logger = logger;
    }

    /** Call once per login, before any other job of this session, with the marks loaded from disk. */
    public CompletableFuture<Handover> login(UUID player, Set<String> marksOnDisk) {
        Set<String> marks = Set.copyOf(marksOnDisk);
        return queue.submit(player, () -> {
            repository.ensureAccount(player, settings.startingBalance());
            AuctionRepository.Reconciled state = repository.reconcile(player, marks, settings.listingDuration());
            if (!state.finishedMarks().isEmpty()) {
                try {
                    players.call(player, store -> {
                        store.removeMarks(state.finishedMarks());
                        return null;
                    });
                } catch (PlayerAccess.PlayerGoneException e) {
                    return Handover.NOTHING;
                }
            }
            return handOver(player, state.pending());
        });
    }

    /** Lists the held item. Returns the listing id, or empty if the held item changed in the meantime. */
    public CompletableFuture<Optional<Long>> sell(UUID seller, byte[] heldItem, long price) {
        if (price < 1 || price > settings.maxPrice()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Price out of range: " + price));
        }
        return queue.submit(seller, () -> {
            long id = repository.prepareListing(seller, heldItem, price, settings.listingDuration());
            crash.reached("sell.prepared");
            boolean taken;
            try {
                taken = players.call(seller, store -> {
                    if (!store.takeFromHand(heldItem, Marks.listing(id))) {
                        return false;
                    }
                    crash.reached("sell.taken");
                    store.save();
                    crash.reached("sell.saved");
                    return true;
                });
            } catch (PlayerAccess.PlayerGoneException e) {
                taken = false;
            }
            if (!taken) {
                repository.discardPrepared(id);
                return Optional.empty();
            }
            // If this fails, the listing stays PREPARING and the next login activates it.
            repository.activateListing(id, settings.listingDuration());
            crash.reached("sell.activated");
            return Optional.of(id);
        });
    }

    public CompletableFuture<Purchase> buy(UUID buyer, long listingId) {
        return queue.submit(buyer, () -> {
            PurchaseResult result = purchase(buyer, listingId);
            Handover handover = result instanceof PurchaseResult.Bought bought
                    ? handOver(buyer, List.of(bought.delivery()))
                    : Handover.NOTHING;
            return new Purchase(result, handover);
        });
    }

    private PurchaseResult purchase(UUID buyer, long listingId) throws SQLException {
        UUID deliveryId = UUID.randomUUID();
        try {
            return repository.purchase(buyer, listingId, deliveryId);
        } catch (CommitUnknownException e) {
            logger.log(Level.WARNING, "Lost the answer to a purchase of listing " + listingId + ", checking it", e);
            Optional<PurchaseResult.Bought> bought;
            try {
                bought = repository.findPurchase(listingId, deliveryId);
            } catch (SQLException stillDown) {
                logger.log(Level.WARNING, "Could not check the purchase of listing " + listingId, stillDown);
                return new PurchaseResult.Unknown();
            }
            if (bought.isPresent()) {
                return bought.get();
            }
            throw new SQLException("Purchase was rolled back", e);
        }
    }

    /** Returns empty if this player cannot cancel the listing. */
    public CompletableFuture<Optional<Handover>> cancel(UUID seller, long listingId) {
        return queue.submit(seller, () -> {
            Optional<Delivery> delivery = repository.cancel(seller, listingId);
            return delivery.isEmpty()
                    ? Optional.empty()
                    : Optional.of(handOver(seller, List.of(delivery.get())));
        });
    }

    /** Tries again to hand over everything the player is owed. */
    public CompletableFuture<Handover> claim(UUID player) {
        return queue.submit(player, () -> handOver(player, repository.pendingDeliveries(player)));
    }

    public CompletableFuture<Long> balance(UUID player) {
        return queue.submit(player, () -> repository.balance(player));
    }

    public CompletableFuture<List<Listing>> browse(UUID viewer, int page, int pageSize) {
        return queue.submit(viewer, () -> repository.activeListings(page, pageSize));
    }

    /** Blocking. Returns the sellers who are owed an item back. */
    public Set<UUID> expireOverdue() throws SQLException {
        return repository.expireOverdue(200);
    }

    /**
     * Item, mark and save happen in one task on the player's thread, so the item cannot move to a chest before the
     * mark is saved. The delivery stays PENDING until the next login proves that the mark is on disk.
     */
    private Handover handOver(UUID player, List<Delivery> deliveries) throws InterruptedException {
        if (deliveries.isEmpty()) {
            return Handover.NOTHING;
        }
        try {
            return players.call(player, store -> {
                Set<String> marks = store.marks();
                int given = 0;
                int waiting = 0;
                for (Delivery delivery : deliveries) {
                    String mark = Marks.delivery(delivery.id());
                    if (marks.contains(mark)) {
                        continue;
                    }
                    try {
                        if (store.give(delivery.item(), mark)) {
                            given++;
                        } else {
                            waiting++;
                        }
                    } catch (RuntimeException e) {
                        logger.log(Level.SEVERE, "Could not hand over delivery " + delivery.id(), e);
                        waiting++;
                    }
                }
                if (given > 0) {
                    crash.reached("delivery.given");
                    store.save();
                    crash.reached("delivery.saved");
                }
                return new Handover(given, waiting);
            });
        } catch (PlayerAccess.PlayerGoneException e) {
            return new Handover(0, deliveries.size());
        }
    }

    @Override
    public void close() {
        queue.close();
    }
}
