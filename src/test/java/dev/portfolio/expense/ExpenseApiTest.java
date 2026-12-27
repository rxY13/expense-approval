package dev.portfolio.expense;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:expense-tests;DB_CLOSE_DELAY=-1",
    "expense.demo.alice-password=alice-test-only",
    "expense.demo.bob-password=bob-test-only",
    "expense.demo.manager2-password=manager2-test-only",
    "expense.demo.manager-password=manager-test-only"
})
class ExpenseApiTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired ExpenseService service;
    @Autowired TransactionTemplate transactions;
    @Autowired InMemoryUserDetailsManager accounts;
    @Autowired PasswordEncoder passwords;

    @Test
    void demoAccountsRequireLoopback() {
        var remote = new MockEnvironment().withProperty("server.address", "0.0.0.0");
        assertThatThrownBy(() -> new SecurityConfig().demoAccounts(remote, passwords))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("127.0.0.1");
    }

    @Test
    void identityAndRoleComeFromTheAuthenticatedAccount() throws Exception {
        var alice = client("alice");
        alice.extraHeaders = Map.of("X-User", "manager", "X-Role", "APPROVER");
        long id = create(alice);
        assertThat(action(alice, id, "submit", 0).status()).isEqualTo(200);
        var before = submittedSnapshot(alice, id);
        assertThat(before.expense().get("owner").asText()).isEqualTo("alice");
        assertThat(before.history().get(1).get("actor").asText()).isEqualTo("alice");
        assertThat(action(alice, id, "approve", 1).status()).isEqualTo(403);
        assertThat(snapshot(alice, id)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"VIEWER", "EMPLOYEE,APPROVER"})
    void ambiguousOrUnsupportedAccountCannotAccessExpenses(String roles) throws Exception {
        // Only the test context creates these accounts. The demo has two mutually exclusive roles.
        String name = "rolecheck";
        accounts.createUser(User.withUsername(name).password(passwords.encode(name + "-test-only"))
            .roles(roles.split(",")).build());
        try {
            var client = client(name);
            assertThat(client.get("/expenses").status()).isEqualTo(403);
            assertThat(client.post("/expenses", sample()).status()).isEqualTo(403);
        } finally {
            accounts.deleteUser(name);
        }
    }

    @Test
    void moneyBoundariesAreExactAndInvalidAmountsNeverCreateRows() throws Exception {
        var alice = client("alice");
        for (Object amount : new Object[]{"0.01", new BigDecimal("9999999999.99")}) {
            var result = alice.post("/expenses", Map.of("amount", amount, "description", "Fare"));
            assertThat(result.status()).isEqualTo(201);
            long id = result.body().get("id").asLong();
            assertThat(db.queryForObject("SELECT amount FROM expense WHERE id = ?", BigDecimal.class, id))
                .isEqualByComparingTo(amount.toString());
        }
        var before = rowCounts();
        for (Object amount : new Object[]{false, "0", "0.009", "1.230", "10000000000.00", "1e10", "1e-3"}) {
            var result = alice.post("/expenses", Map.of("amount", amount, "description", "Fare"));
            assertThat(result.status()).as("amount=%s", amount).isEqualTo(400);
        }
        assertThat(rowCounts()).isEqualTo(before);
    }

    @Test
    void descriptionRequiresDatabaseSafeText() throws Exception {
        var alice = client("alice");
        var before = rowCounts();
        for (Object text : new Object[]{false, 42, 1.5, "train\0fare", "x".repeat(201)}) {
            assertThat(alice.post("/expenses", Map.of("amount", "3.20", "description", text)).status())
                .as("description=%s", text).isEqualTo(400);
        }
        assertThat(rowCounts()).isEqualTo(before);
    }

    @Test
    void ambiguousJsonCannotCreateExpenses() throws Exception {
        var alice = client("alice");
        var before = rowCounts();
        for (String body : new String[]{
                """
                {"amount":"12.34","amount":"40.00","description":"Taxi"}
                """,
                """
                {"amount":"12.34","description":"Taxi"} {}
                """,
                """
                {"amount":"12.34","description":"Taxi","owner":"bob","status":"APPROVED"}
                """}) {
            assertThat(alice.postJson("/expenses", body).status()).as(body).isEqualTo(400);
        }
        assertThat(rowCounts()).isEqualTo(before);
    }

    @Test
    void versionMustBeAJsonInteger() throws Exception {
        var alice = client("alice");
        long id = create(alice);
        var before = snapshot(alice, id);
        for (Object version : new Object[]{"0", false, 0.0, -1}) {
            assertThat(alice.post(expense(id) + "/actions/submit", Map.of("version", version)).status())
                .as("version=%s", version).isEqualTo(400);
        }
        assertThat(snapshot(alice, id)).isEqualTo(before);
    }

    @Test
    void invalidReasonCannotRejectOrAppendAnAudit() throws Exception {
        var alice = client("alice");
        var manager = client("manager");
        long id = create(alice);
        assertThat(action(alice, id, "submit", 0).status()).isEqualTo(200);
        var before = submittedSnapshot(alice, id);
        for (Object reason : new Object[]{false, 42, 1.5, "missing\0receipt", "x".repeat(401)}) {
            var result = manager.post(expense(id) + "/actions/reject", Map.of("version", 1, "comment", reason));
            assertThat(result.status()).as("comment=%s", reason).isEqualTo(400);
        }
        assertThat(snapshot(alice, id)).isEqualTo(before);
    }

    @Test
    void failedInitialAuditRollsBackTheDraft() throws Exception {
        var before = rowCounts();
        long last = db.queryForObject("SELECT COALESCE(MAX(id), 0) FROM expense", Long.class);
        db.execute("ALTER TABLE expense_action ADD CONSTRAINT fail_new_audit CHECK (expense_id <= "
            + last + " OR operation <> 'CREATE')");
        try {
            assertSanitized(client("alice").post("/expenses", sample()));
            assertThatThrownBy(() -> service.create(new ExpenseService.Actor("alice", false),
                new BigDecimal("3.50"), "Taxi")).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(rowCounts()).isEqualTo(before);
        } finally {
            db.execute("ALTER TABLE expense_action DROP CONSTRAINT fail_new_audit");
        }
    }

    private void assertSanitized(Exchange result) {
        assertThat(result.status()).isEqualTo(500);
        assertThat(result.body().path("detail").asText()).isEqualTo("Database operation failed");
        assertThat(result.response().body()).doesNotContain("INSERT", "expense_action", "Exception", "trace");
    }

    @Test
    void approverCannotDecideOwnSubmissionEvenAfterRoleChange() throws Exception {
        var employee = client("alice");
        long id = create(employee);
        action(employee, id, "submit", 0);
        var before = submittedSnapshot(employee, id);
        var original = accounts.loadUserByUsername("alice");
        try {
            accounts.updateUser(User.withUserDetails(original).roles("APPROVER").build());
            var reviewer = client("alice");
            assertThat(action(reviewer, id, "approve", 1).status()).isEqualTo(403);
            assertThat(reviewer.post(expense(id) + "/actions/reject",
                Map.of("version", 1, "comment", "no")).status()).isEqualTo(403);
            assertThat(snapshot(reviewer, id)).isEqualTo(before);
        } finally {
            accounts.updateUser(original);
        }
        assertThat(action(client("manager2"), id, "approve", 1).status()).isEqualTo(200);
    }

    @Test
    void csrfSessionCannotChangePrincipal() throws Exception {
        var alice = client("alice");
        long id = create(alice);
        action(alice, id, "submit", 0);
        var before = submittedSnapshot(alice, id);
        alice.authorization = new Client("manager").authorization;
        assertThat(action(alice, id, "approve", 1).status()).isEqualTo(403);
        assertThat(snapshot(client("alice"), id)).isEqualTo(before);
    }

    @Test
    void rejectAmbiguousDecimalsAndInvisibleText() throws Exception {
        var alice = client("alice");
        var before = rowCounts();
        for (String amount : List.of("1e2", "1.5e1", "1e-2", "+12.34", "01.23", " 12.34 ")) {
            assertThat(alice.post("/expenses", Map.of("amount", amount, "description", "Taxi")).status()).isEqualTo(400);
        }
        assertThat(alice.postJson("/expenses", "{\"amount\":1e2,\"description\":\"Taxi\"}").status()).isEqualTo(400);
        assertThatThrownBy(() -> service.create(new ExpenseService.Actor("alice", false),
            new BigDecimal("12.349"), "Taxi")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var manager = client("manager");
        for (String text : List.of("\u00a0", "\u200b", "\ufeff", "a\u001b", "a\u0007", " ")) {
            assertThat(alice.post("/expenses", Map.of("amount", 1, "description", text)).status()).isEqualTo(400);
            assertThat(manager.post("/expenses/999999/actions/reject",
                Map.of("version", 0, "comment", text)).status()).isEqualTo(400);
        }
        assertThat(rowCounts()).isEqualTo(before);
    }

    @Test
    void auditTimesAndDatabaseChecks() throws Exception {
        var alice = client("alice");
        long id = create(alice);
        var previous = java.time.Instant.MIN;
        for (int version = 0; version <= 2; version++) {
            if (version == 1) action(alice, id, "submit", 0);
            if (version == 2) action(client("manager"), id, "approve", 1);
            var state = snapshot(alice, id);
            var time = state.expense().get("updatedAt").asText();
            assertThat(state.history().get(version).get("createdAt").asText()).isEqualTo(time);
            var current = java.time.OffsetDateTime.parse(time).toInstant();
            assertThat(current).isAfterOrEqualTo(previous);
            previous = current;
        }
        for (String from : List.of("DRAFT", "SUBMITTED")) {
            assertThatThrownBy(() -> db.update("""
                INSERT INTO expense_action(expense_id,version,actor,operation,from_status,to_status,comment_text)
                VALUES (?,3,'manager','REJECT',?,'REJECTED',?)
                """, id, from, from.equals("DRAFT") ? "reason" : " "))
                .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void oldDecisionCannotSurviveWithdrawalRevisionAndResubmission() throws Exception {
        var alice = client("alice");
        var manager = client("manager");
        long id = create(alice);
        action(alice, id, "submit", 0);
        long stale = manager.get(expense(id)).body().get("version").asLong();
        assertThat(action(manager, id, "withdraw", 1).status()).isEqualTo(403);
        assertThat(action(alice, id, "withdraw", 1).status()).isEqualTo(200);
        var path = expense(id) + "/actions/revise";
        var revision = Map.of("amount", "77.80", "description", "Revised", "version", 2);
        assertThat(client("bob").post(path, revision).status()).isEqualTo(404);
        assertThat(alice.post(path, revision).status()).isEqualTo(200);
        assertThat(action(alice, id, "submit", 3).status()).isEqualTo(200);
        var before = snapshot(alice, id);
        assertThat(before.expense().get("version").asLong()).isEqualTo(4);
        assertThat(before.expense().get("amount").decimalValue()).isEqualByComparingTo("77.80");
        assertThat(action(manager, id, "approve", stale).status()).isEqualTo(409);
        assertThat(snapshot(alice, id)).isEqualTo(before);
        assertThat(manager.post(expense(id) + "/actions/reject",
            Map.of("version", 4, "comment", "wrong")).status()).isEqualTo(200);
        assertThat(alice.post(path, Map.of("version", 5, "amount", 2, "description", "Fixed"))
            .body().get("status").asText()).isEqualTo("DRAFT");
    }

    @Test
    void withdrawalAndApprovalContendOnSameVersion() throws Exception {
        var alice = client("alice");
        var manager = client("manager");
        long id = create(alice);
        action(alice, id, "submit", 0);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = transactions.execute(tx -> {
                db.queryForObject("SELECT version FROM expense WHERE id=? FOR UPDATE", Long.class, id);
                var withdraw = pool.submit(() -> action(alice, id, "withdraw", 1));
                var approve = pool.submit(() -> action(manager, id, "approve", 1));
                await().pollInSameThread().atMost(4, TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(db.queryForObject("""
                        SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = SESSION_ID()
                        AND UPPER(TRIM(EXECUTING_STATEMENT)) LIKE 'UPDATE EXPENSE %'
                        """, Integer.class)).isEqualTo(2));
                return List.of(withdraw, approve);
            });
            var first = futures.get(0).get(8, TimeUnit.SECONDS);
            var second = futures.get(1).get(8, TimeUnit.SECONDS);
            assertThat(List.of(first.status(), second.status())).containsExactlyInAnyOrder(200, 409);
            var state = snapshot(alice, id);
            assertThat(state.history().size()).isEqualTo(3);
            assertThat(state.history().get(2).get("operation").asText())
                .isEqualTo(first.status() == 200 ? "WITHDRAW" : "APPROVE");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void simultaneousRetriesReturnOneOriginalResponse() throws Exception {
        var first = client("alice");
        var second = client("alice");
        first.extraHeaders = second.extraHeaders = Map.of("Idempotency-Key", "fare.1");
        var pool = Executors.newFixedThreadPool(2);
        try {
            var gate = new java.util.concurrent.CyclicBarrier(2);
            var responses = List.of(first, second).stream().map(user -> pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return user.post("/expenses", sample());
            })).toList();
            var initial = responses.get(0).get(10, TimeUnit.SECONDS);
            var replay = responses.get(1).get(10, TimeUnit.SECONDS);
            assertThat(initial.status()).isEqualTo(201);
            assertThat(replay.status()).isEqualTo(201);
            assertThat(replay.body()).isEqualTo(initial.body());
            long id = initial.body().get("id").asLong();
            assertThat(action(first, id, "submit", 0).status()).isEqualTo(409);
            second.extraHeaders = Map.of("Idempotency-Key", "submit.1");
            assertThat(action(second, id, "submit", 0).status()).isEqualTo(200);
            assertThat(action(second, id, "submit", 0).status()).isEqualTo(200);
            assertThat(first.post("/expenses", sample()).body()).isEqualTo(initial.body());
            assertThat(snapshot(first, id).history().size()).isEqualTo(2);
            assertThat(first.post("/expenses", Map.of("amount", 7, "description", "Other")).status()).isEqualTo(409);
            var bob = client("bob");
            bob.extraHeaders = first.extraHeaders;
            assertThat(bob.post("/expenses", sample()).status()).isEqualTo(201);
        } finally {
            pool.shutdownNow();
        }
    }

    private Map<String, Object> rowCounts() {
        return db.queryForMap("""
            SELECT (SELECT COUNT(*) FROM expense) AS expenses,
                   (SELECT COUNT(*) FROM expense_action) AS actions
            """);
    }

    @Test
    void requiresBasicAuthenticationAndCsrfForWrites() throws Exception {
        assertThat(new Client(null).get("/expenses").status()).isEqualTo(401);
        assertThat(new Client("alice").post("/expenses", sample()).status()).isEqualTo(403);
    }

    @Test
    void draftBelongsToItsCreatorAndReviewersCannotSeeItEarly() throws Exception {
        var alice = client("alice");
        var draft = create(alice);
        var bob = client("bob");
        var manager = client("manager");
        var before = snapshot(alice, draft);
        assertThat(bob.get(expense(draft)).status()).isEqualTo(404);
        assertThat(bob.get(expense(draft) + "/history").status()).isEqualTo(404);
        assertThat(bob.post(expense(draft) + "/actions/submit", Map.of("version", 0)).status()).isEqualTo(404);
        assertThat(snapshot(alice, draft)).isEqualTo(before);
        assertThat(manager.get(expense(draft)).status()).isEqualTo(404);
        assertThat(manager.get(expense(draft) + "/history").status()).isEqualTo(404);
        assertThat(manager.post("/expenses", sample()).status()).isEqualTo(403);
        assertThat(action(manager, draft, "submit", 0).status()).isEqualTo(403);
        assertThat(snapshot(alice, draft)).isEqualTo(before);
        assertThat(action(alice, draft, "submit", 0).status()).isEqualTo(200);
        assertThat(manager.get(expense(draft)).status()).isEqualTo(200);
        assertThat(bob.get(expense(draft)).status()).isEqualTo(404);
        assertThat(action(manager, draft, "submit", 1).status()).isEqualTo(403);
    }

    @ParameterizedTest(name = "Employee cannot {0} their own submitted expense")
    @ValueSource(strings = {"approve", "reject"})
    void forbiddenDecisionLeavesExpenseAndAuditUnchanged(String decision) throws Exception {
        var alice = client("alice");
        long id = create(alice);
        assertThat(action(alice, id, "submit", 0).status()).isEqualTo(200);
        var before = submittedSnapshot(alice, id);

        // Valid version, CSRF token and reason: the only disqualifier is the role.
        var response = alice.post(expense(id) + "/actions/" + decision,
            Map.of("version", 1, "comment", "Receipt reviewed"));
        assertThat(response.status()).isEqualTo(403);
        assertThat(snapshot(alice, id)).isEqualTo(before);
    }

    @Test
    void approvesWithAnOrderedAppendOnlyHistory() throws Exception {
        var alice = client("alice");
        long id = create(alice);
        assertThat(action(alice, id, "submit", 0).body().get("status").asText()).isEqualTo("SUBMITTED");
        var approved = action(client("manager"), id, "approve", 1);
        assertThat(approved.status()).isEqualTo(200);
        assertThat(approved.body().get("amount").decimalValue()).isEqualByComparingTo("12.34");
        assertThat(approved.body().get("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.body().get("version").asLong()).isEqualTo(2L);

        var history = alice.get(expense(id) + "/history").body();
        assertThat(history.size()).isEqualTo(3);
        assertThat(history.get(0).get("operation").asText()).isEqualTo("CREATE");
        assertThat(history.get(1).get("operation").asText()).isEqualTo("SUBMIT");
        assertThat(history.get(2).get("operation").asText()).isEqualTo("APPROVE");
        assertThat(history.get(2).get("actor").asText()).isEqualTo("manager");
        assertThat(history.get(2).get("fromStatus").asText()).isEqualTo("SUBMITTED");
        assertThat(history.get(2).get("toStatus").asText()).isEqualTo("APPROVED");
    }

    @Test
    void validatesDecimalMoneyAndRequestVersion() throws Exception {
        var alice = client("alice");
        assertThat(alice.post("/expenses", Map.of("amount", -1, "description", "Invalid")).status()).isEqualTo(400);
        assertThat(alice.post("/expenses", Map.of("amount", 1.001, "description", "Invalid")).status()).isEqualTo(400);
        assertThat(alice.post("/expenses", Map.of("amount", 5, "description", " ")).status()).isEqualTo(400);
        long id = create(alice);
        assertThat(alice.post(expense(id) + "/actions/submit", Map.of()).status()).isEqualTo(400);
        assertThat(alice.post(expense(id) + "/actions/submit", Map.of("version", 0.9)).status()).isEqualTo(400);
        assertThat(alice.get(expense(id)).body().get("version").asLong()).isZero();
        assertThat(alice.get("/expenses?limit=101").status()).isEqualTo(400);
        assertThat(action(alice, id, "not-an-action", 0).status()).isEqualTo(400);
    }

    @Test
    void rejectionRequiresAReasonAndPreventsLaterApproval() throws Exception {
        var alice = client("alice");
        var manager = client("manager");
        long id = create(alice);
        assertThat(action(alice, id, "submit", 0).status()).isEqualTo(200);
        assertThat(action(manager, id, "reject", 1).status()).isEqualTo(400);
        assertThat(action(manager, id, "approve", 0).status()).isEqualTo(409);
        var refused = manager.post(expense(id) + "/actions/reject",
            Map.of("version", 1, "comment", "Missing receipt"));
        assertThat(refused.body().get("status").asText()).isEqualTo("REJECTED");
        assertThat(action(manager, id, "approve", 2).status()).isEqualTo(409);
        assertThat(alice.get(expense(id) + "/history").body().get(2).get("comment").asText())
            .isEqualTo("Missing receipt");
    }

    @Test
    void competingApprovalAndRejectionOnlyProduceOneDecision() throws Exception {
        var alice = client("alice");
        var approverOne = client("manager");
        var approverTwo = client("manager2");
        long id = create(alice);
        assertThat(action(alice, id, "submit", 0).status()).isEqualTo(200);
        var before = submittedSnapshot(alice, id);

        record Decisions(Future<Exchange> approve, Future<Exchange> reject) {}
        var pool = Executors.newFixedThreadPool(2);
        Exchange approval;
        Exchange rejection;
        try {
            var requests = transactions.execute(tx -> {
                // Hold this row until BOTH real HTTP transactions have read v1 and reached UPDATE.
                assertThat(db.queryForObject(
                    "SELECT version FROM expense WHERE id = ? AND status = 'SUBMITTED' FOR UPDATE",
                    Long.class, id)).isEqualTo(1L);
                var approve = pool.submit(() -> approverOne.post(expense(id) + "/actions/approve",
                    Map.of("version", 1, "comment", "Receipt verified")));
                var reject = pool.submit(() -> approverTwo.post(expense(id) + "/actions/reject",
                    Map.of("version", 1, "comment", "Receipt missing")));
                // Same thread keeps SESSION_ID() bound to the test's lock-holding connection.
                await().pollInSameThread().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(db.queryForObject("""
                        SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS
                        WHERE BLOCKER_ID = SESSION_ID()
                          AND UPPER(TRIM(EXECUTING_STATEMENT)) LIKE 'UPDATE EXPENSE %'
                        """, Integer.class)).as("concurrent expense updates waiting on this lock").isEqualTo(2));
                return new Decisions(approve, reject);
            });
            // The test transaction has released its lock. Either decision may win.
            approval = requests.approve().get(10, TimeUnit.SECONDS);
            rejection = requests.reject().get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(new int[]{approval.status(), rejection.status()}).containsExactlyInAnyOrder(200, 409);
        boolean approved = approval.status() == 200;
        String finalStatus = approved ? "APPROVED" : "REJECTED";
        var after = snapshot(alice, id);
        assertThat(after.expense()).isEqualTo(approved ? approval.body() : rejection.body());
        assertThat(after.expense().get("status").asText()).isEqualTo(finalStatus);
        assertThat(after.expense().get("version").asLong()).isEqualTo(2);
        assertThat(after.history().size()).isEqualTo(before.history().size() + 1);
        assertThat(after.history().get(0)).isEqualTo(before.history().get(0));
        assertThat(after.history().get(1)).isEqualTo(before.history().get(1));
        var event = after.history().get(2);
        assertThat(event.get("version").asLong()).isEqualTo(2);
        assertThat(event.get("actor").asText()).isEqualTo(approved ? "manager" : "manager2");
        assertThat(event.get("operation").asText()).isEqualTo(approved ? "APPROVE" : "REJECT");
        assertThat(event.get("fromStatus").asText()).isEqualTo("SUBMITTED");
        assertThat(event.get("toStatus").asText()).isEqualTo(finalStatus);
        assertThat(event.get("comment").asText()).isEqualTo(approved ? "Receipt verified" : "Receipt missing");
        System.out.printf("Concurrent decisions: approve=%d, reject=%d, status=%s, version=2, audit=2->3%n",
            approval.status(), rejection.status(), finalStatus);
    }

    @Test
    void rollsBackTheStateChangeIfAuditWriteFails() throws Exception {
        var alice = client("alice");
        long id = create(alice);
        assertThat(action(alice, id, "submit", 0).status()).isEqualTo(200);
        var before = submittedSnapshot(alice, id);
        db.execute("ALTER TABLE expense_action ADD CONSTRAINT test_audit_failure CHECK (expense_id <> "
            + id + " OR operation <> 'APPROVE')");
        try {
            assertSanitized(action(client("manager"), id, "approve", 1));
            assertThatThrownBy(() -> service.apply(id, new ExpenseService.Actor("manager", true),
                ExpenseService.Operation.APPROVE, 1, null)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(snapshot(alice, id)).isEqualTo(before);
        } finally {
            db.execute("ALTER TABLE expense_action DROP CONSTRAINT test_audit_failure");
        }
    }

    @Test
    void ownerPaginationDoesNotLeakOtherEmployeesRequests() throws Exception {
        var alice = client("alice");
        var bob = client("bob");
        long first = create(alice);
        create(bob);
        long last = create(alice);
        var page = alice.get("/expenses?after=" + (first - 1) + "&limit=1").body();
        assertThat(page.get("items").get(0).get("id").asLong()).isEqualTo(first);
        assertThat(page.get("nextAfter").asLong()).isEqualTo(first);
        var next = alice.get("/expenses?after=" + first + "&limit=1").body();
        assertThat(next.get("items").get(0).get("id").asLong()).isEqualTo(last);
        assertThat(next.get("nextAfter").isNull()).isTrue();
    }

    @Test
    void statusFilterPreservesVisibilityAndPagination() throws Exception {
        var alice = client("alice");
        var bob = client("bob");
        var manager = client("manager");
        long first = create(alice);
        long draft = create(bob);
        long second = create(bob);
        assertThat(action(alice, first, "submit", 0).status()).isEqualTo(200);
        assertThat(action(bob, second, "submit", 0).status()).isEqualTo(200);
        String pending = "/expenses?status=SUBMITTED&limit=1&after=";
        var page = manager.get(pending + (first - 1)).body();
        assertThat(page.get("items").get(0).get("id").asLong()).isEqualTo(first);
        assertThat(page.get("nextAfter").asLong()).isEqualTo(first);
        assertThat(manager.get(pending + first).body().get("items").get(0).get("id").asLong()).isEqualTo(second);
        assertThat(manager.get("/expenses?status=DRAFT&after=" + (draft - 1)).body().get("items").size()).isZero();
        assertThat(alice.get(pending + first).body().get("items").size()).isZero();
        assertThat(manager.get("/expenses?status=UNKNOWN").status()).isEqualTo(400);
    }

    private record Snapshot(JsonNode expense, JsonNode history) {}

    private Snapshot submittedSnapshot(Client reader, long id) throws Exception {
        var result = snapshot(reader, id);
        assertThat(result.expense().get("status").asText()).isEqualTo("SUBMITTED");
        assertThat(result.expense().get("version").asLong()).isEqualTo(1);
        assertThat(result.history().size()).isEqualTo(2);
        assertThat(result.history().get(0).get("operation").asText()).isEqualTo("CREATE");
        assertThat(result.history().get(1).get("operation").asText()).isEqualTo("SUBMIT");
        return result;
    }

    private Snapshot snapshot(Client reader, long id) throws Exception {
        var detail = reader.get(expense(id));
        var history = reader.get(expense(id) + "/history");
        assertThat(detail.status()).isEqualTo(200);
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.body().isArray()).isTrue();
        return new Snapshot(detail.body(), history.body());
    }

    private Client client(String user) throws Exception {
        var client = new Client(user);
        var response = client.get("/csrf");
        assertThat(response.status()).isEqualTo(200);
        client.csrfHeader = response.body().get("headerName").asText();
        client.csrfToken = response.body().get("token").asText();
        return client;
    }

    private long create(Client user) throws Exception {
        var result = user.post("/expenses", sample());
        assertThat(result.status()).isEqualTo(201);
        long id = result.body().get("id").asLong();
        assertThat(result.response().headers().firstValue("Location")).contains("/api" + expense(id));
        return id;
    }

    private static Map<String, Object> sample() {
        return Map.of("amount", "12.34", "description", "Synthetic metro ticket");
    }

    private static String expense(long id) {
        return "/expenses/" + id;
    }

    private static Exchange action(Client user, long id, String action, long version) throws Exception {
        return user.post(expense(id) + "/actions/" + action, Map.of("version", version));
    }

    record Exchange(int status, JsonNode body, HttpResponse<String> response) {}

    private class Client {
        private String authorization;
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager())
            .connectTimeout(Duration.ofSeconds(5)).build();
        private String csrfHeader;
        private String csrfToken;
        private Map<String, String> extraHeaders = Map.of();

        Client(String user) {
            authorization = user == null ? null : "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + user + "-test-only").getBytes(StandardCharsets.UTF_8));
        }

        Exchange get(String path) throws Exception {
            return execute(request(path).GET().build());
        }

        Exchange post(String path, Map<String, ?> payload) throws Exception {
            return postJson(path, json.writeValueAsString(payload));
        }

        Exchange postJson(String path, String payload) throws Exception {
            var builder = request(path).header("Content-Type", "application/json");
            if (csrfHeader != null) {
                builder.header(csrfHeader, csrfToken);
            }
            return execute(builder.POST(HttpRequest.BodyPublishers.ofString(payload)).build());
        }

        private HttpRequest.Builder request(String path) {
            var result = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path))
                .timeout(Duration.ofSeconds(10)).header("Accept", "application/json, application/problem+json");
            extraHeaders.forEach(result::header);
            if (authorization != null) {
                result.header("Authorization", authorization);
            }
            return result;
        }

        private Exchange execute(HttpRequest request) throws Exception {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new Exchange(response.statusCode(),
                response.body().isBlank() ? null : json.readTree(response.body()), response);
        }
    }
}
