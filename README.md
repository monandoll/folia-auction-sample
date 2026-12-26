# Auction house sample (Folia 26.3, MariaDB)

A small auction house that focuses on one thing: money and items stay correct when players race each other, the
database connection drops, or the server dies in the middle of a trade.

It was written with AI assistance.

## Two players buy the same listing and the server crashes

- The purchase locks the listing row. The second buyer waits, then sees that the listing is sold and pays nothing.
- Status, both balances, two ledger rows and one `PENDING` delivery are written in a single transaction.
- **Crash before COMMIT:** nothing happened. The listing is still active and nobody paid.
- **Crash after COMMIT:** the buyer paid, the seller was paid, and the item is still owed. It is handed over at the
  next login.
- **Crash during the hand-over:** the item and a mark with the delivery ID go into the same player file. After a crash
  either both are there or neither is, so the item is handed over exactly once.

`saveData()` does not report a failed write to the caller. A delivery therefore becomes `DELIVERED` only at the next
login, when the mark was really read back from disk.

Selling works the same way in reverse: `PREPARING` listing, take the item and set a mark, save, `ACTIVE`.

## Where to look

| File | What it does |
|---|---|
| `core/AuctionRepository.java` | All SQL. Start with `purchase` and `reconcile` |
| `core/AuctionService.java` | Order of database and inventory steps |
| `core/Database.java` | Transactions, retries, unknown COMMIT results |
| `bukkit/FoliaPlayerAccess.java` | Runs inventory work on the thread that owns the player |
| `resources/schema.sql` | Tables and constraints |

No database call runs on a tick thread. Jobs of one player run in order.

## Build and test

Needs Java 25. The tests need an empty MariaDB and **delete all rows in it**.

```
docker compose up -d
./gradlew build
```

To use another test database, set `AUCTION_TEST_URL`, `AUCTION_TEST_USER` and `AUCTION_TEST_PASSWORD`.
`./gradlew assemble` builds the jar without tests.

The tests cover 50 buyers on one listing, players buying from each other, buying against cancelling and expiry, random
trades by 8 players, a connection cut during COMMIT, and a JVM killed at 8 different steps. Inventories are simulated
with files, so the Bukkit classes are not covered by these tests.

## Commands

`/ah list [page]`, `/ah sell <price>`, `/ah buy <id>`, `/ah cancel <id>`, `/ah claim`, `/ah balance`

All text is in `messages.yml` (UTF-8, MiniMessage).

## Limits

- One server per database. Player files are not shared between servers.
- If the server cannot write a player file and then crashes, an item listed in that moment can be duplicated. Do not
  use `disable-saving` for players.
- Restoring an old backup of only the player files or only the database breaks the link between them.
- No menu, search, fees or listing limit per player.

## Libraries

Folia API, HikariCP 7.1.0, MariaDB Connector/J 3.5.11. Tests use JUnit 6.1.3 and SLF4J Simple 2.0.17.
