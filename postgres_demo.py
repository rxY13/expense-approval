"""Run two packaged API processes against one disposable schema on local PostgreSQL."""
import json
import sys
import os
import re
import secrets
import subprocess
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, ExitStack
from pathlib import Path

from demo import Client, JAR, USERS, launch

PSQL = ["psql", "-X", "-w", "-qAt", "-v", "ON_ERROR_STOP=1"]
# All interpolated SQL identifiers are generated here. The expense ID is converted to int.
SCHEMA = "expense_test_" + secrets.token_hex(10)


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def sql(query):
    return subprocess.check_output([*PSQL, "-c", query], encoding="utf-8", timeout=6).strip()


def snapshot(expense_id):
    return json.loads(sql(f"""
        SELECT json_build_array(row_to_json(e),
               (SELECT json_agg(a ORDER BY a.version) FROM {SCHEMA}.expense_action a
                WHERE a.expense_id = e.id))
        FROM {SCHEMA}.expense e WHERE e.id = {expense_id}
    """))


@contextmanager
def lock_submitted_row(expense_id):
    # Release the row even when a request fails. Neither application acquires this test lock.
    with subprocess.Popen(PSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as lock:
        lock.stdin.write(f"""BEGIN;
            SET LOCAL lock_timeout = '3s';
            SET LOCAL idle_in_transaction_session_timeout = '12s';
            SELECT version FROM {SCHEMA}.expense
            WHERE id = {expense_id} AND status = 'SUBMITTED' FOR UPDATE;
            \\echo ready
""")
        lock.stdin.flush()
        try:
            check(lock.stdout.readline().strip() == "1" and lock.stdout.readline().strip() == "ready",
                  "Could not lock the submitted expense at version 1")
            yield
        finally:
            failed = sys.exc_info()[0] is not None
            try:
                lock.communicate("ROLLBACK;\n", timeout=4)
                if not failed:
                    check(lock.returncode == 0, "Locking session failed")
            except (OSError, subprocess.TimeoutExpired):
                lock.kill()
                lock.wait(timeout=4)
                if not failed:
                    raise


def wait_for_both_updates():
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        count = sql(f"""
            SELECT count(DISTINCT application_name) FROM pg_stat_activity
            WHERE datname = current_database() AND usename = current_user
              AND application_name IN ('{SCHEMA}_a', '{SCHEMA}_b')
              AND wait_event_type = 'Lock' AND state = 'active'
              AND lower(ltrim(query)) LIKE 'update expense %'
              AND cardinality(pg_blocking_pids(pid)) > 0
        """)
        if count == "2":
            print("PostgreSQL observed both API processes waiting at UPDATE.")
            return
        time.sleep(0.05)
    raise RuntimeError("Two concurrent blocked UPDATEs were not observed")


@contextmanager
def launch_pair(folder, passwords, url, credentials):
    with ExitStack() as left, ExitStack() as right:
        with ThreadPoolExecutor(max_workers=2) as pool:
            first = pool.submit(left.enter_context, launch(folder, passwords, "a", jdbc_url=url + "_a",
                                                           db_env=credentials))
            second = pool.submit(right.enter_context, launch(folder, passwords, "b", jdbc_url=url + "_b",
                                                             db_env=credentials))
            ports = first.result(timeout=55), second.result(timeout=55)
        yield ports


def verify(first, second, passwords):
    alice = Client(first, "alice", passwords["alice"])
    reader = Client(second, "alice", passwords["alice"])
    manager_a = Client(first, "manager", passwords["manager"])
    manager_b = Client(second, "manager2", passwords["manager2"])
    item = alice.request("/expenses", {"amount": "12.34", "description": "Train ticket"}, expected=201)
    expense_id = int(item["id"])
    path = f"/expenses/{expense_id}"
    submitted = alice.request(path + "/actions/submit", {"version": 0})
    check(reader.request(path) == submitted, "Second process did not read the submitted expense")
    before = snapshot(expense_id)
    check((before[0]["status"], before[0]["version"]) == ("SUBMITTED", 1)
          and [e["operation"] for e in before[1]] == ["CREATE", "SUBMIT"], "Unexpected initial rows")

    for employee, action in [(alice, "approve"), (reader, "reject")]:
        employee.request(path + "/actions/" + action, {"version": 1, "comment": "Checked"}, expected=403)
        check(snapshot(expense_id) == before, f"Denied {action} changed the expense or audit")
        print(f"Employee {action}=403, expense and audit unchanged.")

    with lock_submitted_row(expense_id):
        code, raw = manager_a.exchange(path + "/actions/approve", {"version": 1})
        check(code in (409, 503) and json.loads(raw)["status"] == code, f"Lock timeout returned {code}: {raw[:180]!r}")
    print(f"Lock timeout HTTP {code}")
    check(snapshot(expense_id) == before, "Timed out decision changed persisted state")
    with ThreadPoolExecutor(max_workers=2) as pool:
        with lock_submitted_row(expense_id):
            approve = pool.submit(manager_a.exchange, path + "/actions/approve",
                                  {"version": 1, "comment": "Receipt verified"})
            reject = pool.submit(manager_b.exchange, path + "/actions/reject",
                                 {"version": 1, "comment": "Receipt missing"})
            wait_for_both_updates()
        a, b = approve.result(timeout=10), reject.result(timeout=10)
    check(sorted([a[0], b[0]]) == [200, 409], f"Expected one success and one conflict, got {a[0]}, {b[0]}")
    winner, operation, status, comment = (
        (a, "APPROVE", "APPROVED", "Receipt verified") if a[0] == 200
        else (b, "REJECT", "REJECTED", "Receipt missing"))
    row, events = snapshot(expense_id)
    check((row["status"], row["version"]) == (status, 2), "Unexpected committed expense")
    check(len(events) == 3 and events[:2] == before[1], "Expected exactly one appended audit row")
    event = events[-1]
    check((event["version"], event["actor"], event["operation"], event["from_status"],
           event["to_status"], event["comment_text"]) == (2, "manager" if a[0] == 200 else "manager2", operation, "SUBMITTED", status, comment),
          "The audit row does not match the successful request")
    check(alice.request(path) == reader.request(path) == json.loads(winner[1]), "Inconsistent API state")
    history = alice.request(path + "/history")
    check(history == reader.request(path + "/history") and len(history) == 3
          and history[-1]["operation"] == operation, "Inconsistent API history")
    print(f"PostgreSQL PASS: approve={a[0]}, reject={b[0]}, status={status}, version=2, audit=2->3 ({operation}).")


def main():
    check(JAR.is_file(), "First run mvn clean verify")
    check(all(os.getenv(key) for key in ("PGDATABASE", "PGUSER", "PGPASSWORD")),
          "Set PGDATABASE, PGUSER and PGPASSWORD for a local disposable test database")
    database = os.environ["PGDATABASE"]
    port = int(os.getenv("PGPORT", "5432"))
    check(re.fullmatch(r"[A-Za-z0-9_]+", database) and 1 <= port <= 65535, "Invalid database name or port")
    os.environ.update(PGHOST="127.0.0.1", PGHOSTADDR="127.0.0.1", PGPORT=str(port), PGCONNECT_TIMEOUT="4", PGCLIENTENCODING="UTF8")
    credentials = {"SPRING_DATASOURCE_USERNAME": os.environ["PGUSER"],
                   "SPRING_DATASOURCE_PASSWORD": os.environ["PGPASSWORD"]}
    url = f"jdbc:postgresql://127.0.0.1:{port}/{database}?currentSchema={SCHEMA}&ApplicationName={SCHEMA}"
    passwords = {user: secrets.token_urlsafe(24) for user in USERS}
    print("PostgreSQL", sql("SHOW server_version"))
    sql(f"CREATE SCHEMA {SCHEMA}")
    try:
        with tempfile.TemporaryDirectory(prefix="expense-pg-") as tmp:
            folder = Path(tmp)
            for isolation in ("READ_COMMITTED", "REPEATABLE_READ", "SERIALIZABLE"):
                print("Isolation:", isolation)
                credentials["SPRING_DATASOURCE_HIKARI_TRANSACTIONISOLATION"] = "TRANSACTION_" + isolation
                with launch_pair(folder, passwords, url, credentials) as (a, b):
                    verify(a, b, passwords)
            plans = sql(f"""
                BEGIN;
                INSERT INTO {SCHEMA}.expense(owner_name, amount, description, status, version)
                SELECT 'other', 1, 'fixture', 'DRAFT', 0 FROM generate_series(1,10000);
                ANALYZE {SCHEMA}.expense;
                EXPLAIN SELECT * FROM {SCHEMA}.expense WHERE owner_name='alice' AND id>0 ORDER BY id LIMIT 25;
                EXPLAIN SELECT * FROM {SCHEMA}.expense WHERE status='APPROVED' AND id>0 ORDER BY id LIMIT 25;
                ROLLBACK;
            """)
            check("idx_expense_owner_id" in plans and "idx_expense_status_id" in plans, plans)
            print("Both pagination indexes used.")
    finally:
        sql(f"DROP SCHEMA IF EXISTS {SCHEMA} CASCADE")


if __name__ == "__main__":
    main()
