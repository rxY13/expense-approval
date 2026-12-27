package dev.portfolio.expense;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class ExpenseRequests {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    ExpenseRequests(JdbcTemplate db, ObjectMapper json, PlatformTransactionManager manager) {
        this.db = db;
        this.json = json;
        this.tx = new TransactionTemplate(manager);
        tx.setTimeout(5);
    }

    ExpenseService.Expense run(ExpenseService.Actor actor, String key, String operation, long id,
                               Object body, Supplier<ExpenseService.Expense> write) {
        if (key == null) return write.get();
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Idempotency-Key");
        }
        String request = encode(java.util.List.of(actor.approver(), operation, id, body));
        try {
            return tx.execute(status -> {
                db.update("INSERT INTO expense_request(actor,request_key,request_data) VALUES (?,?,?)",
                    actor.username(), key, request);
                var result = write.get();
                db.update("UPDATE expense_request SET response_data=? WHERE actor=? AND request_key=?",
                    encode(result), actor.username(), key);
                return result;
            });
        } catch (DuplicateKeyException duplicate) {
            // PostgreSQL aborts a transaction on unique violation. Read only after rollback.
            return db.query("""
                SELECT request_data,response_data FROM expense_request WHERE actor=? AND request_key=?
                """, (rs, row) -> {
                    if (!request.equals(rs.getString(1))) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "Key already used");
                    }
                    try {
                        return json.readValue(rs.getString(2), ExpenseService.Expense.class);
                    } catch (JsonProcessingException ex) {
                        throw new IllegalStateException("Unreadable stored response", ex);
                    }
                }, actor.username(), key).stream().findFirst().orElseThrow(() -> duplicate);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize expense request", ex);
        }
    }
}
