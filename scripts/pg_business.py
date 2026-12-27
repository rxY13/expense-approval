"""Ordinary expense workflows against a disposable PostgreSQL instance on loopback."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path
import json, os, secrets, socket, subprocess, sys, tempfile

from demo import Client, JAR, USERS, launch
from postgres_demo import launch_pair, SCHEMA, check, sql, snapshot, lock_submitted_row, wait_for_both_updates


def run(*command, **kwargs):
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL, text=True, timeout=30, **kwargs)


@contextmanager
def database(folder, port):
    data = str(folder / "db")
    try:
        run("pg_ctl", "-D", data, "-l", str(folder / "pg.log"), "-w", "-t", "20",
            "-o", f"-h 127.0.0.1 -p {port} -c jit=off", "start")
    except subprocess.CalledProcessError:
        if (folder / "pg.log").exists():
            print((folder / "pg.log").read_text(errors="replace")[-2000:])
        raise
    try:
        yield
    finally:
        run("pg_ctl", "-D", data, "-m", "fast", "-w", "-t", "20", "stop")


def create_cluster(folder):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    admin = secrets.token_urlsafe(24)
    with tempfile.NamedTemporaryFile(mode="w", dir=folder, delete=False) as f:
        f.write(admin + "\n")
    try:
        run("initdb", "-D", str(folder / "db"), "-U", "local_owner", "--no-locale",
            "-E", "UTF8", "--auth=scram-sha-256", "--pwfile=" + f.name)
    finally:
        Path(f.name).unlink(missing_ok=True)
    with (folder / "db" / "postgresql.conf").open("a", encoding="ascii") as conf:
        conf.write("\nunix_socket_directories = ''\n")
    os.environ.update(PGHOST="127.0.0.1", PGHOSTADDR="127.0.0.1", PGPORT=str(port),
                      PGDATABASE="expenses", PGUSER="expense_test", PGCONNECT_TIMEOUT="5", PGCLIENTENCODING="UTF8",
                      PGPASSWORD=secrets.token_urlsafe(24))
    admin_env = dict(os.environ, PGUSER="local_owner", PGDATABASE="postgres",
                     NEW_APP_PASSWORD=os.environ["PGPASSWORD"], PGPASSWORD=admin)
    return port, admin_env


def exercise(a, b, passwords):
    emp = Client(a, "alice", passwords["alice"])
    reader = Client(b, "alice", passwords["alice"])
    first = Client(a, "manager", passwords["manager"])
    second = Client(b, "manager2", passwords["manager2"])
    stored = {}
    for mode, amount, description in [("approve", "32.50", "市内交通"),
                                      ("reject", "8.20", "公交车票"),
                                      ("race", "50.75", "火车票")]:
        draft = emp.request("/expenses", {"amount":amount, "description":description}, expected=201)
        eid = int(draft["id"])
        path = f"/expenses/{eid}"
        check((draft["status"],draft["version"]) == ("DRAFT",0), "draft")
        check(sql(f"SELECT amount::text FROM {SCHEMA}.expense WHERE id={eid}") == amount, "decimal")
        submitted = emp.request(path+"/actions/submit", {"version":0})
        check((submitted["status"], submitted["version"]) == ("SUBMITTED",1), "submit")
        check(reader.request(path) == submitted, "other JVM must see submission")
        check(eid in [x["id"] for x in second.request("/expenses?status=SUBMITTED")["items"]], "queue")
        before = snapshot(eid)
        check([e["operation"] for e in before[1]] == ["CREATE","SUBMIT"], "first two events")
        print(mode, "create=201 DRAFT v0; submit=200 SUBMITTED v1; second JVM sees queue; amount="+amount)
        approve = {"version":1, "comment":"票据已核对"}
        reject = {"version":1, "comment":"缺少收据"}
        if mode == "race":
            with ThreadPoolExecutor(max_workers=2) as pool:
                with lock_submitted_row(eid):
                    r1 = pool.submit(first.exchange, path+"/actions/approve", approve)
                    r2 = pool.submit(second.exchange, path+"/actions/reject", reject)
                    wait_for_both_updates()
                x, y = r1.result(timeout=10), r2.result(timeout=10)
            check(sorted([x[0], y[0]]) == [200,409], "expected one terminal transition")
            decision = "approve" if x[0] == 200 else "reject"
            response = json.loads((x if x[0] == 200 else y)[1])
            print("race", "approve="+str(x[0]), "reject="+str(y[0]))
        else:
            decision = mode
            payload = approve if decision == "approve" else reject
            response = second.request(path+"/actions/"+mode, payload)
            committed = snapshot(eid)
            stale, other = ("reject",reject) if mode=="approve" else ("approve",approve)
            code, _ = first.exchange(path+"/actions/"+stale, other)
            check(code == 409 and snapshot(eid) == committed, "stale write changed data")
            print(mode, "decision=200; stale opposite decision=409; SQL snapshots identical")
        state, comment = ("APPROVED",approve["comment"]) if decision == "approve" else ("REJECTED",reject["comment"])
        row, events = snapshot(eid)
        check((row["status"], row["version"], row["description"]) == (state,2,description), "row")
        check(len(events)==3 and events[:2]==before[1], "exactly one new audit")
        last = events[-1]
        check((last["operation"], last["from_status"], last["to_status"],last["version"],
               last["comment_text"],last["actor"]) == (decision.upper(),"SUBMITTED",state,2,comment,
                   "manager" if mode == "race" and decision == "approve" else "manager2"),
              "audit winner")
        detail, history = reader.request(path), reader.request(path+"/history")
        check(emp.request(path)==detail==response, "details differ")
        check(emp.request(path+"/history")==history and [h["operation"] for h in history]==
              ["CREATE","SUBMIT",decision.upper()], "history differs")
        stored[eid] = ([row,events],detail,history)
        print(mode, "final="+state, "version=2; audit=2->3; two JVM reads identical")
    return stored


def main():
    check(JAR.is_file(), "Build the project with Maven first")
    with tempfile.TemporaryDirectory(prefix="expense-regression-") as tmp:
        folder = Path(tmp)
        port, admin_env = create_cluster(folder)
        passwords = {u:secrets.token_urlsafe(24) for u in USERS}
        db_env = {"SPRING_DATASOURCE_USERNAME":os.environ["PGUSER"],
                  "SPRING_DATASOURCE_PASSWORD":os.environ["PGPASSWORD"]}
        url = f"jdbc:postgresql://127.0.0.1:{port}/expenses?currentSchema={SCHEMA}&ApplicationName={SCHEMA}"
        with database(folder, port):
            run("psql","-X","-w","-v","ON_ERROR_STOP=1",env=admin_env,input=
                "\\getenv generated NEW_APP_PASSWORD\nCREATE ROLE expense_test LOGIN PASSWORD :'generated';\n"
                "CREATE DATABASE expenses OWNER expense_test;\n")
            print("PostgreSQL",sql("SHOW server_version"))
            sql(f"CREATE SCHEMA {SCHEMA}")
            with launch_pair(folder, passwords, url, db_env) as (a, b):
                stored = exercise(a,b,passwords)
            subprocess.run([sys.executable, str(Path(__file__).resolve().parents[1] / "postgres_demo.py")],
                           check=True, timeout=240)
        print("Both JVMs stopped; PostgreSQL stopped.")
        with database(folder, port):
            with launch(folder,passwords,"restart",jdbc_url=url+"_restart",db_env=db_env) as c:
                reader = Client(c, "alice", passwords["alice"])
                for eid, (db,detail,history) in stored.items():
                    path=f"/expenses/{eid}"
                    check(snapshot(eid)==db, "SQL data after restart")
                    check(reader.request(path)==detail and reader.request(path+"/history")==history,
                          "HTTP data after restart")
                counts = sql(f"SELECT (SELECT count(*) FROM {SCHEMA}.expense), (SELECT count(*) FROM {SCHEMA}.expense_action)")
                check(counts=="3|9","total count")
                print("Restart PostgreSQL + fresh JVM: 3 expenses, 9 audit rows; SQL and HTTP snapshots all identical.")
    print("PASS: isolated PostgreSQL regression complete. Temporary instance stopped and removed.")


if __name__ == "__main__":
    main()

