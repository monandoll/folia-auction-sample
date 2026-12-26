package auction.core;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** All SQL. Lock order is always the listing first, then accounts sorted by UUID. */
public final class AuctionRepository {
    public record Reconciled(List<Delivery> pending, List<String> finishedMarks) {
    }

    private final Database database;
    private final CrashPoint crash;

    public AuctionRepository(Database database, CrashPoint crash) {
        this.database = database;
        this.crash = crash;
    }

    // ---- accounts ----

    public void ensureAccount(UUID player, long startingBalance) throws SQLException {
        database.transaction(c -> {
            int created = update(c, "INSERT IGNORE INTO accounts (player_uuid, balance) VALUES (?, ?)",
                    bytes(player), startingBalance);
            if (created == 1 && startingBalance > 0) {
                addLedger(c, null, player, startingBalance, "DEPOSIT");
            }
            return null;
        });
    }

    public long balance(UUID player) throws SQLException {
        return database.transaction(c -> {
            try (PreparedStatement s = prepare(c, "SELECT balance FROM accounts WHERE player_uuid = ?", bytes(player));
                 ResultSet r = s.executeQuery()) {
                return r.next() ? r.getLong(1) : 0L;
            }
        });
    }

    // ---- listings ----

    /** Records the listing before the item leaves the inventory. Nobody can buy it yet. */
    public long prepareListing(UUID seller, byte[] item, long price, Duration duration) throws SQLException {
        return database.transaction(c -> {
            try (PreparedStatement s = c.prepareStatement("""
                    INSERT INTO listings (seller_uuid, item_data, price, status, created_at, expires_at)
                    VALUES (?, ?, ?, 'PREPARING', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) + INTERVAL ? SECOND)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                bind(s, bytes(seller), item, price, duration.toSeconds());
                s.executeUpdate();
                try (ResultSet keys = s.getGeneratedKeys()) {
                    keys.next();
                    return keys.getLong(1);
                }
            }
        });
    }

    public boolean activateListing(long id, Duration duration) throws SQLException {
        return database.transaction(c -> activate(c, id, duration));
    }

    private static boolean activate(Connection c, long id, Duration duration) throws SQLException {
        return update(c, """
                UPDATE listings SET status = 'ACTIVE', expires_at = UTC_TIMESTAMP(3) + INTERVAL ? SECOND
                WHERE id = ? AND status = 'PREPARING'
                """, duration.toSeconds(), id) == 1;
    }

    /** Only call this when the item certainly never left the inventory. */
    public void discardPrepared(long id) throws SQLException {
        database.transaction(c -> update(c,
                "UPDATE listings SET status = 'CANCELLED' WHERE id = ? AND status = 'PREPARING'", id));
    }

    public List<Listing> activeListings(int page, int pageSize) throws SQLException {
        return database.transaction(c -> {
            List<Listing> listings = new ArrayList<>();
            try (PreparedStatement s = prepare(c, """
                    SELECT id, seller_uuid, item_data, price, TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(3), expires_at)
                    FROM listings WHERE status = 'ACTIVE' AND expires_at > UTC_TIMESTAMP(3)
                    ORDER BY expires_at, id LIMIT ? OFFSET ?
                    """, pageSize, (long) page * pageSize);
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    listings.add(new Listing(r.getLong(1), uuid(r.getBytes(2)), r.getBytes(3), r.getLong(4),
                            Duration.ofSeconds(r.getLong(5))));
                }
            }
            return listings;
        });
    }

    /** Returns the delivery that gives the item back, or empty if this player cannot cancel the listing. */
    public Optional<Delivery> cancel(UUID seller, long listingId) throws SQLException {
        return database.transaction(c -> {
            byte[] item;
            try (PreparedStatement s = prepare(c, """
                    SELECT item_data FROM listings
                    WHERE id = ? AND seller_uuid = ? AND status = 'ACTIVE' FOR UPDATE
                    """, listingId, bytes(seller));
                 ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                item = r.getBytes(1);
            }
            update(c, "UPDATE listings SET status = 'CANCELLED' WHERE id = ?", listingId);
            Delivery delivery = new Delivery(UUID.randomUUID(), item);
            addDelivery(c, delivery, listingId, seller);
            return Optional.of(delivery);
        });
    }

    /** Closes overdue listings and returns the sellers who are owed an item. */
    public Set<UUID> expireOverdue(int limit) throws SQLException {
        List<Long> overdue = database.transaction(c -> {
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement s = prepare(c, """
                    SELECT id FROM listings WHERE status = 'ACTIVE' AND expires_at <= UTC_TIMESTAMP(3)
                    ORDER BY expires_at LIMIT ?
                    """, limit);
                 ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    ids.add(r.getLong(1));
                }
            }
            return ids;
        });
        Set<UUID> sellers = new HashSet<>();
        for (long id : overdue) {
            expire(id).ifPresent(sellers::add);
        }
        return sellers;
    }

    private Optional<UUID> expire(long id) throws SQLException {
        return database.transaction(c -> {
            UUID seller;
            byte[] item;
            try (PreparedStatement s = prepare(c, """
                    SELECT seller_uuid, item_data FROM listings
                    WHERE id = ? AND status = 'ACTIVE' AND expires_at <= UTC_TIMESTAMP(3) FOR UPDATE
                    """, id);
                 ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                seller = uuid(r.getBytes(1));
                item = r.getBytes(2);
            }
            update(c, "UPDATE listings SET status = 'EXPIRED' WHERE id = ?", id);
            addDelivery(c, new Delivery(UUID.randomUUID(), item), id, seller);
            return Optional.of(seller);
        });
    }

    // ---- purchase ----

    /** Money, listing status, ledger and the owed item change together or not at all. */
    public PurchaseResult purchase(UUID buyer, long listingId, UUID deliveryId) throws SQLException {
        PurchaseResult result = database.<PurchaseResult>transaction(c -> {
            UUID seller;
            byte[] item;
            long price;
            try (PreparedStatement s = prepare(c, """
                    SELECT seller_uuid, item_data, price FROM listings
                    WHERE id = ? AND status = 'ACTIVE' AND expires_at > UTC_TIMESTAMP(3) FOR UPDATE
                    """, listingId);
                 ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return new PurchaseResult.NotAvailable();
                }
                seller = uuid(r.getBytes(1));
                item = r.getBytes(2);
                price = r.getLong(3);
            }
            if (seller.equals(buyer)) {
                return new PurchaseResult.OwnListing();
            }

            // Two players may buy from each other right now, so everyone locks accounts in the same order.
            boolean buyerFirst = buyer.compareTo(seller) < 0;
            long firstBalance = lockBalance(c, buyerFirst ? buyer : seller);
            long secondBalance = lockBalance(c, buyerFirst ? seller : buyer);
            long buyerBalance = buyerFirst ? firstBalance : secondBalance;
            long sellerBalance = buyerFirst ? secondBalance : firstBalance;
            if (buyerBalance < price) {
                return new PurchaseResult.InsufficientFunds(buyerBalance, price);
            }

            setBalance(c, buyer, buyerBalance - price);
            setBalance(c, seller, Math.addExact(sellerBalance, price));
            update(c, "UPDATE listings SET status = 'SOLD', buyer_uuid = ? WHERE id = ?", bytes(buyer), listingId);
            addLedger(c, listingId, buyer, -price, "PURCHASE");
            addLedger(c, listingId, seller, price, "SALE");
            Delivery delivery = new Delivery(deliveryId, item);
            addDelivery(c, delivery, listingId, buyer);
            crash.reached("purchase.beforeCommit");
            return new PurchaseResult.Bought(delivery, price);
        });
        crash.reached("purchase.committed");
        return result;
    }

    /**
     * Finds out what happened to a purchase whose COMMIT got no answer. Locking the listing waits for the old
     * transaction to end, so an empty result means it was rolled back.
     */
    public Optional<PurchaseResult.Bought> findPurchase(long listingId, UUID deliveryId) throws SQLException {
        return database.transaction(c -> {
            long price;
            try (PreparedStatement s = prepare(c, "SELECT price FROM listings WHERE id = ? FOR UPDATE", listingId);
                 ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                price = r.getLong(1);
            }
            try (PreparedStatement s = prepare(c, "SELECT item_data FROM deliveries WHERE id = ?", bytes(deliveryId));
                 ResultSet r = s.executeQuery()) {
                return r.next()
                        ? Optional.of(new PurchaseResult.Bought(new Delivery(deliveryId, r.getBytes(1)), price))
                        : Optional.empty();
            }
        });
    }

    // ---- deliveries ----

    public List<Delivery> pendingDeliveries(UUID player) throws SQLException {
        return database.transaction(c -> pending(c, player));
    }

    /**
     * Brings the database in line with the player file that was just loaded from disk.
     *
     * @param marksOnDisk marks read at login, before this session changed anything
     */
    public Reconciled reconcile(UUID player, Set<String> marksOnDisk, Duration listingDuration) throws SQLException {
        return database.transaction(c -> {
            List<String> finished = new ArrayList<>();
            for (String mark : marksOnDisk) {
                boolean settledNow = Marks.isDelivery(mark)
                        ? update(c, """
                                UPDATE deliveries SET status = 'DELIVERED', delivered_at = UTC_TIMESTAMP(3)
                                WHERE id = ? AND player_uuid = ? AND status = 'PENDING'
                                """, bytes(Marks.deliveryId(mark)), bytes(player)) == 1
                        : activate(c, Marks.listingId(mark), listingDuration);
                if (!settledNow) {
                    // Settled in an earlier session. Marks settled now stay until the next login.
                    finished.add(mark);
                }
            }
            // A listing that is still PREPARING has no mark on disk, so its item never left the inventory.
            update(c, "UPDATE listings SET status = 'CANCELLED' WHERE seller_uuid = ? AND status = 'PREPARING'",
                    bytes(player));
            return new Reconciled(pending(c, player), finished);
        });
    }

    private static List<Delivery> pending(Connection c, UUID player) throws SQLException {
        List<Delivery> deliveries = new ArrayList<>();
        try (PreparedStatement s = prepare(c, """
                SELECT id, item_data FROM deliveries WHERE player_uuid = ? AND status = 'PENDING' ORDER BY created_at
                """, bytes(player));
             ResultSet r = s.executeQuery()) {
            while (r.next()) {
                deliveries.add(new Delivery(uuid(r.getBytes(1)), r.getBytes(2)));
            }
        }
        return deliveries;
    }

    // ---- helpers ----

    private static long lockBalance(Connection c, UUID player) throws SQLException {
        try (PreparedStatement s = prepare(c, "SELECT balance FROM accounts WHERE player_uuid = ? FOR UPDATE",
                bytes(player));
             ResultSet r = s.executeQuery()) {
            if (!r.next()) {
                throw new SQLException("No account for " + player);
            }
            return r.getLong(1);
        }
    }

    private static void setBalance(Connection c, UUID player, long balance) throws SQLException {
        update(c, "UPDATE accounts SET balance = ? WHERE player_uuid = ?", balance, bytes(player));
    }

    private static void addLedger(Connection c, Long listingId, UUID player, long amount, String reason)
            throws SQLException {
        update(c, """
                INSERT INTO ledger (listing_id, player_uuid, amount, reason, created_at)
                VALUES (?, ?, ?, ?, UTC_TIMESTAMP(3))
                """, listingId, bytes(player), amount, reason);
    }

    private static void addDelivery(Connection c, Delivery delivery, long listingId, UUID player) throws SQLException {
        update(c, """
                INSERT INTO deliveries (id, listing_id, player_uuid, item_data, status, created_at)
                VALUES (?, ?, ?, ?, 'PENDING', UTC_TIMESTAMP(3))
                """, bytes(delivery.id()), listingId, bytes(player), delivery.item());
    }

    private static int update(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = prepare(c, sql, values)) {
            return s.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... values) throws SQLException {
        PreparedStatement statement = c.prepareStatement(sql);
        try {
            bind(statement, values);
            return statement;
        } catch (SQLException e) {
            statement.close();
            throw e;
        }
    }

    private static void bind(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            statement.setObject(i + 1, values[i]);
        }
    }

    private static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
                .array();
    }

    private static UUID uuid(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
