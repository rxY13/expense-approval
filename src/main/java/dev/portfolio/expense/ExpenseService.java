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
        WITHDRAW(Status.SUBMITTED, Status.DRAFT),
        REVISE(Status.DRAFT, Status.DRAFT),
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

    private final java.time.Clock clock;

    ExpenseService(JdbcTemplate db, java.time.Clock clock) {
        this.clock = clock;
        this.db = db;
    }

    @Transactional(timeout = 5)
    public Expense create(Actor actor, BigDecimal amount, String description) {
        if (actor.approver()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only employees create expense requests");
        }
        validateFields(amount, description);
        var now = OffsetDateTime.now(clock);
        var keys = new GeneratedKeyHolder();
        db.update(conn -> {
            var stmt = conn.prepareStatement("""
                INSERT INTO expense(owner_name, amount, description, status, version, updated_at)
                VALUES (?, ?, ?, 'DRAFT', 0, ?)
                """, new String[]{"id"});
            stmt.setString(1, actor.username());
            stmt.setBigDecimal(2, amount);
            stmt.setString(3, description.strip());
            stmt.setObject(4, now);
            return stmt;
        }, keys);
        long id = keys.getKey().longValue();
        insertAction(id, 0L, actor.username(), "CREATE", null, Status.DRAFT, null, now);
        return find(id);
    }

    @Transactional(readOnly = true)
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

    @Transactional(readOnly = true)
    public Expense visibleExpense(long id, Actor actor) {
        var expense = find(id);
        boolean visible = actor.approver() ? expense.status() != Status.DRAFT
                                          : expense.owner().equals(actor.username());
        if (!visible) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Expense not found");
        }
        return expense;
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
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
        return change(id, actor, operation, version, comment, null, null);
    }

    @Transactional(timeout = 5)
    public Expense revise(long id, Actor actor, long version, BigDecimal amount, String description) {
        validateFields(amount, description);
        return change(id, actor, Operation.REVISE, version, null, amount, description.strip());
    }

    private Expense change(long id, Actor actor, Operation operation, long version, String comment,
                           BigDecimal amount, String description) {
        boolean decision = operation == Operation.APPROVE || operation == Operation.REJECT;
        boolean allowed = decision == actor.approver();
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Your role cannot perform this action");
        }
        validateComment(operation, comment);
        var before = visibleExpense(id, actor);
        if (actor.approver() && before.owner().equals(actor.username())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot review your own expense");
        }
        if (before.version() != version) {
            throw conflict("Version changed; reload before deciding again");
        }
        if (operation == Operation.REVISE && amount == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Revision requires new fields");
        }
        boolean reviseRejected = operation == Operation.REVISE && before.status() == Status.REJECTED;
        if (!reviseRejected && before.status() != operation.from) {
            throw conflict("Action is not valid for the current status");
        }
        var now = OffsetDateTime.now(clock);
        if (now.isBefore(before.updatedAt())) now = before.updatedAt();
        int changed = db.update("""
            UPDATE expense SET status = ?, version = version + 1, updated_at = ?,
                amount = ?, description = ?
            WHERE id = ? AND status = ? AND version = ?
              AND ((? AND owner_name <> ?) OR (NOT ? AND owner_name = ?))
            """, operation.to.name(), now, amount == null ? before.amount() : amount,
            description == null ? before.description() : description, id, before.status().name(), version,
            actor.approver(), actor.username(), actor.approver(), actor.username());
        if (changed != 1) {
            throw conflict("Version changed; reload before deciding again");
        }
        insertAction(id, version + 1, actor.username(), operation.name(), before.status(), operation.to,
            comment == null || comment.isBlank() ? null : comment.strip(), now);
        return find(id);
    }

    static void validateComment(Operation operation, String comment) {
        validateText(comment, 400, operation == Operation.REJECT);
    }

    static void validateFields(BigDecimal amount, String description) {
        if (amount == null || amount.scale() > 2 || amount.scale() < 0 || amount.signum() <= 0
                || amount.compareTo(new BigDecimal("9999999999.99")) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid amount");
        }
        validateText(description, 200, true);
    }

    private static void validateText(String text, int max, boolean required) {
        if (required && (text == null || text.codePoints().allMatch(Character::isSpaceChar))
                || text != null && (text.length() > max || text.codePoints().anyMatch(ch ->
                    Character.isISOControl(ch) || Character.getType(ch) == Character.FORMAT))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid text");
        }
    }

    private Expense find(long id) {
        return db.query("SELECT * FROM expense WHERE id = ?", ExpenseService::toExpense, id)
            .stream().findFirst().orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Expense not found"));
    }

    private void insertAction(long id, long version, String actor, String operation, Status from, Status to,
                              String comment, OffsetDateTime now) {
        db.update("""
            INSERT INTO expense_action(expense_id, version, actor, operation, from_status, to_status, comment_text, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """, id, version, actor, operation, from == null ? null : from.name(), to.name(), comment, now);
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
