package auction.core;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ThreadLocalRandom;

public final class Database implements AutoCloseable {
    private static final int MAX_ATTEMPTS = 6;

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final HikariDataSource pool;

    public Database(String jdbcUrl, String user, String password, int poolSize) {
        HikariConfig config = new HikariConfig();
        config.setDriverClassName("org.mariadb.jdbc.Driver");
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(poolSize);
        config.setConnectionTimeout(10_000);
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        // The socket timeout must stay above the lock wait, or a normal wait looks like a lost connection.
        config.addDataSourceProperty("socketTimeout", "20000");
        config.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout = 10");
        config.setPoolName("auction");
        this.pool = new HikariDataSource(config);
    }

    public void createSchema() throws SQLException, IOException {
        String sql;
        try (InputStream in = Database.class.getResourceAsStream("/schema.sql")) {
            if (in == null) {
                throw new IOException("schema.sql is missing");
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            for (String part : sql.split(";")) {
                if (!part.isBlank()) {
                    statement.execute(part);
                }
            }
        }
    }

    /**
     * Runs work in one transaction and retries it when MariaDB rolled it back because of a lock conflict.
     * Work may run more than once, so it must not change anything outside the database.
     */
    public <T> T transaction(Work<T> work) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return runOnce(work);
            } catch (SQLException e) {
                if (e instanceof CommitUnknownException || !isLockConflict(e) || attempt == MAX_ATTEMPTS) {
                    throw e;
                }
            }
            pause(attempt);
        }
    }

    private <T> T runOnce(Work<T> work) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            T result;
            try {
                result = work.run(connection);
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    // The connection is gone. MariaDB rolls back on its own.
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
            try {
                connection.commit();
            } catch (SQLException e) {
                throw new CommitUnknownException(e);
            }
            return result;
        }
    }

    private static boolean isLockConflict(SQLException e) {
        return switch (e.getErrorCode()) {
            case 1213, // deadlock
                 1205, // lock wait timeout
                 1020 -> true; // record changed since last read (snapshot isolation)
            default -> false;
        };
    }

    private static void pause(int attempt) throws SQLException {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 5 + 20L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while retrying", e);
        }
    }

    @Override
    public void close() {
        pool.close();
    }
}
