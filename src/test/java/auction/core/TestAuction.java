package auction.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** One running "server" on the test database, with fake players that live in files. */
final class TestAuction implements AutoCloseable, PlayerAccess {
    static final String URL = env("AUCTION_TEST_URL", "jdbc:mariadb://127.0.0.1:3307/auction_test");
    static final String USER = env("AUCTION_TEST_USER", "auction");
    static final String PASSWORD = env("AUCTION_TEST_PASSWORD", "auction");
    static final long START = 1_000;

    final Database database;
    final AuctionRepository repository;
    final AuctionService service;
    private final Path folder;
    private final Map<UUID, FakePlayer> online = new ConcurrentHashMap<>();

    TestAuction(Path folder) {
        this(folder, URL, CrashPoint.NONE);
    }

    TestAuction(Path folder, String url, CrashPoint crash) {
        this.folder = folder;
        this.database = new Database(url, USER, PASSWORD, 10);
        this.repository = new AuctionRepository(database, crash);
        this.service = new AuctionService(repository, this,
                new AuctionService.Settings(START, 1_000_000, Duration.ofHours(1)), crash,
                Logger.getLogger("auction-test"));
    }

    static void resetDatabase() throws Exception {
        try (Database database = new Database(URL, USER, PASSWORD, 1)) {
            database.createSchema();
            database.transaction(c -> {
                try (Statement s = c.createStatement()) {
                    for (String table : List.of("deliveries", "ledger", "listings", "accounts")) {
                        s.executeUpdate("DELETE FROM " + table);
                    }
                }
                return null;
            });
        }
    }

    /** Loads the player from disk, like a real login. */
    FakePlayer login(UUID id, int capacity) {
        FakePlayer player = new FakePlayer(folder.resolve(id + ".dat"), capacity);
        online.put(id, player);
        service.login(id, player.marks()).join();
        return player;
    }

    UUID newPlayer() {
        UUID id = UUID.randomUUID();
        login(id, 36);
        return id;
    }

    void logout(UUID id) {
        FakePlayer player = online.remove(id);
        player.save();
    }

    FakePlayer player(UUID id) {
        return online.get(id);
    }

    /** Gives the item to the seller and lists it through the normal path. */
    long list(UUID seller, String item, long price) {
        player(seller).put(item);
        return service.sell(seller, bytes(item), price).join().orElseThrow();
    }

    @Override
    public <T> T call(UUID id, Function<PlayerStore, T> task) throws PlayerGoneException {
        FakePlayer player = online.get(id);
        if (player == null) {
            throw new PlayerGoneException();
        }
        synchronized (player) {
            return task.apply(player);
        }
    }

    long number(String sql) throws SQLException {
        return database.transaction(c -> {
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
                r.next();
                return r.getLong(1);
            }
        });
    }

    void execute(String sql) throws SQLException {
        database.transaction(c -> {
            try (Statement s = c.createStatement()) {
                return s.executeUpdate(sql);
            }
        });
    }

    String status(long listing) throws SQLException {
        return database.transaction(c -> {
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT status FROM listings WHERE id = " + listing)) {
                r.next();
                return r.getString(1);
            }
        });
    }

    long deliveries(String status) throws SQLException {
        return number("SELECT COUNT(*) FROM deliveries WHERE status = '" + status + "'");
    }

    /** Must hold after every test, whatever happened. */
    void assertBooksBalance() throws SQLException {
        assertEquals(number("SELECT COUNT(*) * " + START + " FROM accounts"),
                number("SELECT COALESCE(SUM(balance), 0) FROM accounts"), "total money changed");
        assertEquals(0, number("""
                SELECT COUNT(*) FROM accounts a
                WHERE a.balance <> (SELECT COALESCE(SUM(l.amount), 0) FROM ledger l WHERE l.player_uuid = a.player_uuid)
                """), "a balance does not match its ledger");
        assertEquals(0, number("""
                SELECT COUNT(*) FROM listings l
                WHERE (SELECT COUNT(*) FROM ledger g WHERE g.listing_id = l.id) <> IF(l.status = 'SOLD', 2, 0)
                """), "ledger rows do not match the sales");
        assertEquals(0, number("""
                SELECT COUNT(*) FROM listings l LEFT JOIN deliveries d ON d.listing_id = l.id
                WHERE (l.status = 'SOLD' AND (d.id IS NULL OR d.player_uuid <> l.buyer_uuid))
                   OR (l.status = 'EXPIRED' AND (d.id IS NULL OR d.player_uuid <> l.seller_uuid))
                   OR (l.status IN ('PREPARING', 'ACTIVE') AND d.id IS NOT NULL)
                """), "deliveries do not match the listings");
    }

    static byte[] bytes(String item) {
        return item.getBytes(StandardCharsets.UTF_8);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null ? fallback : value;
    }

    @Override
    public void close() {
        service.close();
        database.close();
    }
}
