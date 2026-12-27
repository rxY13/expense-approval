package dev.portfolio.expense;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class DatabaseErrors {
    @ExceptionHandler({ConcurrencyFailureException.class, DuplicateKeyException.class})
    ProblemDetail conflict() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Concurrent write conflict");
    }

    @ExceptionHandler({org.springframework.dao.QueryTimeoutException.class, TransactionTimedOutException.class})
    ProblemDetail unavailable() {
        return ProblemDetail.forStatus(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @ExceptionHandler({DataAccessException.class, org.springframework.transaction.TransactionSystemException.class})
    ProblemDetail failed(RuntimeException error) {
        // Some drivers expose PostgreSQL lock timeouts as uncategorized SQL exceptions.
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql) {
                String state = sql.getSQLState();
                if ("40001".equals(state) || "40P01".equals(state)) return conflict();
                if ("55P03".equals(state) || "57014".equals(state) || "HYT00".equals(state)) {
                    return unavailable();
                }
            }
        }
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Database operation failed");
    }
}
