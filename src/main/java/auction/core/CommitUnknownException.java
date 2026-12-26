package auction.core;

import java.sql.SQLException;

/** COMMIT was sent but its answer was lost, so the transaction may or may not have been applied. */
public final class CommitUnknownException extends SQLException {
    private static final long serialVersionUID = 1L;

    public CommitUnknownException(SQLException cause) {
        super("Commit outcome unknown", cause.getSQLState(), cause.getErrorCode(), cause);
    }
}
