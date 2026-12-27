package dev.portfolio.expense;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class ExpenseService {
    enum Status { DRAFT, SUBMITTED, APPROVED, REJECTED }

    enum Operation {
        SUBMIT(Status.DRAFT, Status.SUBMITTED),
        APPROVE(Status.SUBMITTED, Status.APPROVED),
        REJECT(Status.SUBMITTED, Status.REJECTED);

        final Status from;
        final Status to;

        Operation(Status from, Status to) {
            this.from = from;
            this.to = to;
        }

        static Operation parse(String value) {
            try {
                return valueOf(value.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown action");
            }
        }
    }

    record Actor(String username, boolean approver) {}
    record Expense(long id, String owner, BigDecimal amount, String description, Status status,
                   long version, OffsetDateTime updatedAt) {}
    record Event(long version, String actor, String operation, Status fromStatus, Status toStatus,
                 String comment, OffsetDateTime createdAt) {}

    private final JdbcTemplate db;

    ExpenseService(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional(timeout = 5)
    public Expense create(Actor actor, BigDecimal amount, String description) {
        if (actor.approver()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only employees create expense requests");
        }
        var keys = new GeneratedKeyHolder();
        db.update(conn -> {
            var stmt = conn.prepareStatement("""
                INSERT INTO expense(owner_name, amount, description, status, version)
                VALUES (?, ?, ?, 'DRAFT', 0)
                """, new String[]{"id"});
            stmt.setString(1, actor.username());
            stmt.setBigDecimal(2, amount);
            stmt.setString(3, description.strip());
            return stmt;
        }, keys);
        long id = keys.getKey().longValue();
        insertAction(id, 0L, actor.username(), "CREATE", null, Status.DRAFT, null);
        return find(id);
    }

    public List<Expense> list(Actor actor, int limit, long after, Status status) {
        // Only hardcoded SQL fragments are joined; all input values are bound parameters.
        var sql = new StringBuilder("SELECT * FROM expense WHERE id > ?");
        var args = new ArrayList<Object>();
        args.add(after);
        if (actor.approver()) {
            sql.append(" AND status <> 'DRAFT'");
        } else {
            sql.append(" AND owner_name = ?");
            args.add(actor.username());
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status.name());
        }
        sql.append(" ORDER BY id LIMIT ?");
        args.add(limit);
        return db.query(sql.toString(), ExpenseService::toExpense, args.toArray());
    }

    public Expense visibleExpense(long id, Actor actor) {
        var expense = find(id);
        boolean visible = actor.approver() ? expense.status() != Status.DRAFT
                                          : expense.owner().equals(actor.username());
        if (!visible) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Expense not found");
        }
        return expense;
    }

    public List<Event> history(long id, Actor actor) {
        visibleExpense(id, actor);
        return db.query("""
            SELECT version, actor, operation, from_status, to_status, comment_text, created_at
            FROM expense_action WHERE expense_id = ? ORDER BY version
            """, (rs, row) -> {
                String from = rs.getString("from_status");
                return new Event(rs.getLong("version"), rs.getString("actor"), rs.getString("operation"),
                    from == null ? null : Status.valueOf(from), Status.valueOf(rs.getString("to_status")),
                    rs.getString("comment_text"), rs.getObject("created_at", OffsetDateTime.class));
            }, id);
    }

    @Transactional(timeout = 5)
    public Expense apply(long id, Actor actor, Operation operation, long version, String comment) {
        boolean allowed = operation == Operation.SUBMIT ? !actor.approver() : actor.approver();
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Your role cannot perform this action");
        }
        var before = visibleExpense(id, actor);
        if (actor.approver() && before.owner().equals(actor.username())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot review your own expense");
        }
        if (before.version() != version) {
            throw conflict("Version changed; reload before deciding again");
        }
        if (before.status() != operation.from) {
            throw conflict("Action is not valid for the current status");
        }
        if (operation == Operation.REJECT && (comment == null || comment.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Rejection requires a reason");
        }
        int changed = db.update("""
            UPDATE expense SET status = ?, version = version + 1, updated_at = CURRENT_TIMESTAMP
            WHERE id = ? AND status = ? AND version = ?
              AND ((? AND owner_name <> ?) OR (NOT ? AND owner_name = ?))
            """, operation.to.name(), id, operation.from.name(), version,
            actor.approver(), actor.username(), actor.approver(), actor.username());
        if (changed != 1) {
            throw conflict("Version changed; reload before deciding again");
        }
        insertAction(id, version + 1, actor.username(), operation.name(), operation.from, operation.to,
            comment == null || comment.isBlank() ? null : comment.strip());
        return find(id);
    }

    private Expense find(long id) {
        return db.query("SELECT * FROM expense WHERE id = ?", ExpenseService::toExpense, id)
            .stream().findFirst().orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Expense not found"));
    }

    private void insertAction(long id, long version, String actor, String operation, Status from, Status to,
                              String comment) {
        db.update("""
            INSERT INTO expense_action(expense_id, version, actor, operation, from_status, to_status, comment_text)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """, id, version, actor, operation, from == null ? null : from.name(), to.name(), comment);
    }

    private static Expense toExpense(ResultSet rs, int row) throws SQLException {
        return new Expense(rs.getLong("id"), rs.getString("owner_name"), rs.getBigDecimal("amount"),
            rs.getString("description"), Status.valueOf(rs.getString("status")), rs.getLong("version"),
            rs.getObject("updated_at", OffsetDateTime.class));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
