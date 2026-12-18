package sh.libre.scim.core.exceptions;

import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.PessimisticLockException;
import jakarta.persistence.QueryTimeoutException;
import java.sql.SQLException;
import java.sql.SQLNonTransientException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import org.apache.commons.lang3.exception.ExceptionUtils;

/** A temporary database failure while reading or saving a SCIM mapping. */
public class TransientScimMappingException extends ScimPropagationException {
    public TransientScimMappingException(String message, Throwable cause) {
        super(message, cause);
    }

    @Override public boolean isTransient() { return true; }

    public static boolean isTransientDatabaseFailure(Throwable failure) {
        // JPA providers can wrap the original JDBC exception several levels deep.
        for (Throwable cause : ExceptionUtils.getThrowableList(failure)) {
            if (cause instanceof QueryTimeoutException || cause instanceof LockTimeoutException
                    || cause instanceof OptimisticLockException || cause instanceof PessimisticLockException
                    || cause instanceof SQLTransientException || cause instanceof SQLRecoverableException) {
                return true;
            }
            if (cause instanceof SQLNonTransientException) return false;
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                // Some drivers report connection failures (08) and transaction
                // rollbacks (40) only through SQLState.
                String state = sql.getSQLState();
                if (state.startsWith("08") || state.startsWith("40")) return true;
            }
        }
        return false;
    }
}
