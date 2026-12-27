package dev.portfolio.expense;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class ExpenseApi {
    // Keep both H2 and PostgreSQL text fields free of NUL characters.
    private static final String NO_NUL = "[^\\x00]*";

    record CreateExpense(
        @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal amount,
        @NotBlank @Size(max = 200) @Pattern(regexp = NO_NUL) String description) {}
    record Action(@NotNull @Min(0) Long version,
                  @Size(max = 400) @Pattern(regexp = NO_NUL) String comment) {}
    record Revision(@NotNull @Min(0) Long version, @NotNull BigDecimal amount,
                    @NotBlank @Size(max = 200) String description) {}
    record CsrfResponse(String headerName, String token) {}
    record Page(List<ExpenseService.Expense> items, Long nextAfter) {}

    private final ExpenseService service;

    private final ExpenseRequests requests;

    ExpenseApi(ExpenseService service, ExpenseRequests requests) {
        this.requests = requests;
        this.service = service;
    }

    @GetMapping("/csrf")
    ResponseEntity<CsrfResponse> csrf(CsrfToken csrf) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
            .body(new CsrfResponse(csrf.getHeaderName(), csrf.getToken()));
    }

    @GetMapping("/expenses")
    Page list(Authentication auth, @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit,
              @RequestParam(defaultValue = "0") @Min(0) long after,
              @RequestParam(required = false) ExpenseService.Status status) {
        var results = service.list(actor(auth), limit + 1, after, status);
        return results.size() > limit
            ? new Page(results.subList(0, limit), results.get(limit - 1).id())
            : new Page(results, null);
    }

    @PostMapping(path = "/expenses", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ExpenseService.Expense> create(Authentication auth, @Valid @RequestBody CreateExpense body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        var actor = actor(auth);
        var expense = requests.run(actor, key, "CREATE", 0, body,
            () -> service.create(actor, body.amount(), body.description()));
        return ResponseEntity.created(URI.create("/api/expenses/" + expense.id())).body(expense);
    }

    @GetMapping("/expenses/{id}")
    ExpenseService.Expense get(Authentication auth, @PathVariable long id) {
        return service.visibleExpense(id, actor(auth));
    }

    @GetMapping("/expenses/{id}/history")
    List<ExpenseService.Event> history(Authentication auth, @PathVariable long id) {
        return service.history(id, actor(auth));
    }

    @PostMapping(path = "/expenses/{id}/actions/{action}", consumes = MediaType.APPLICATION_JSON_VALUE)
    ExpenseService.Expense apply(Authentication auth, @PathVariable long id, @PathVariable String action,
                                 @Valid @RequestBody Action body,
                                 @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        var operation = ExpenseService.Operation.parse(action);
        ExpenseService.validateComment(operation, body.comment());
        var actor = actor(auth);
        return requests.run(actor, key, operation.name(), id, body,
            () -> service.apply(id, actor, operation, body.version(), body.comment()));
    }

    @PostMapping(path = "/expenses/{id}/actions/revise", consumes = MediaType.APPLICATION_JSON_VALUE)
    ExpenseService.Expense revise(Authentication auth, @PathVariable long id, @Valid @RequestBody Revision body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        var actor = actor(auth);
        return requests.run(actor, key, "REVISE", id, body,
            () -> service.revise(id, actor, body.version(), body.amount(), body.description()));
    }

    private static ExpenseService.Actor actor(Authentication auth) {
        boolean employee = auth.getAuthorities().stream().anyMatch(a -> "ROLE_EMPLOYEE".equals(a.getAuthority()));
        boolean approver = auth.getAuthorities().stream().anyMatch(a -> "ROLE_APPROVER".equals(a.getAuthority()));
        if (employee == approver) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Exactly one expense role is required");
        }
        return new ExpenseService.Actor(auth.getName(), approver);
    }
}
