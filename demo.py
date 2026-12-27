"""Run the packaged API on loopback with temporary data; no extra packages."""
import base64
import json
import os
import re
import secrets
import subprocess
import tempfile
import time
from contextlib import contextmanager
from http.cookiejar import CookieJar
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request

JAR = Path(__file__).resolve().parent / "target" / "expense-approval-0.1.0.jar"
USERS = ("alice", "bob", "manager", "manager2")


class Client:
    def __init__(self, port, user, password):
        self.base = f"http://127.0.0.1:{port}/api"
        self.opener = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()))
        self.headers = {"Accept": "application/json, application/problem+json",
                        "Authorization": "Basic " + base64.b64encode(
                            f"{user}:{password}".encode()).decode()}
        csrf = self.request("/csrf")
        self.headers[csrf["headerName"]] = csrf["token"]

    def request(self, path, payload=None, expected=200):
        status, raw = self.exchange(path, payload)
        if status != expected:
            raise RuntimeError(f"{path}: expected HTTP {expected}, got {status}: {raw[:220]!r}")
        return json.loads(raw) if raw else None

    def exchange(self, path, payload):
        headers = self.headers.copy()
        data = None
        if payload is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req = Request(self.base + path, data=data, headers=headers)
        try:
            with self.opener.open(req, timeout=8) as res:
                status, raw = res.status, res.read()
        except HTTPError as exc:
            with exc:
                status, raw = exc.code, exc.read()
        return status, raw


@contextmanager
def launch(workdir, passwords, label, *, jdbc_url="jdbc:h2:file:./data/expenses;WRITE_DELAY=0", db_env=None):
    env = os.environ.copy()
    env.update(db_env or {})
    for user, password in passwords.items():
        env["EXPENSE_DEMO_" + user.upper() + "_PASSWORD"] = password
    log_path = workdir / f"{label}.log"
    with log_path.open("wb") as log:
        app = subprocess.Popen(
            ["java", "-jar", str(JAR), "--server.port=0", "--server.address=127.0.0.1",
             "--spring.datasource.url=" + jdbc_url],
            cwd=workdir, env=env, stdout=log, stderr=subprocess.STDOUT,
        )
        try:
            deadline = time.monotonic() + 45
            while time.monotonic() < deadline:
                log_text = log_path.read_text(encoding="utf-8", errors="replace")
                match = re.search(r"Tomcat started on port (\d+)", log_text)
                if match and "Started ExpenseApplication" in log_text:
                    break
                if app.poll() is not None:
                    raise RuntimeError(log_text[-5000:])
                time.sleep(0.2)
            else:
                raise RuntimeError("Timed out starting the API:\n" + log_text[-3000:])
            yield int(match.group(1))
        finally:
            app.terminate()
            try:
                app.wait(timeout=10)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait(timeout=5)


def main():
    if not JAR.is_file():
        raise SystemExit("Missing JAR. First run: mvn clean verify")
    passwords = {user: secrets.token_urlsafe(24) for user in USERS}
    with tempfile.TemporaryDirectory(prefix="expense-demo-") as tmp:
        workdir = Path(tmp)
        with launch(workdir, passwords, "first-start") as port:
            alice, bob, manager = [Client(port, u, passwords[u]) for u in USERS[:3]]
            new = alice.request("/expenses", {"description": "示例：交通费", "amount": "32.50"}, expected=201)
            path = f'/expenses/{new["id"]}'
            bob.request(path, expected=404)
            manager.request(path, expected=404)
            print("1. Alice 创建了草稿；Bob 和经理都看不到未提交的草稿。")
            alice.request(path + "/actions/submit", {"version": 0})
            pending = manager.request("/expenses?status=SUBMITTED")
            if [row["id"] for row in pending["items"]] != [new["id"]]:
                raise RuntimeError("The manager's pending queue is incorrect.")
            approved = manager.request(path + "/actions/approve", {"version": 1, "comment": "示例：已核对"})
            manager.request(path + "/actions/reject", {"version": 1, "comment": "旧决定"}, expected=409)
            if approved.get("status") != "APPROVED" or approved.get("version") != 2:
                raise RuntimeError("Unexpected final state.")
            print("2. 经理在待审列表找到已提交的单据并批准；旧版本审批被拒绝（HTTP 409）。")
            history = alice.request(path + "/history")
            if [event.get("operation") for event in history] != ["CREATE", "SUBMIT", "APPROVE"]:
                raise RuntimeError(f"Unexpected audit sequence: {history}")
            print("3. 查询到三条审计记录：CREATE → SUBMIT → APPROVE。")
        with launch(workdir, passwords, "restart") as port:
            reader = Client(port, "alice", passwords["alice"])
            if reader.request(path).get("status") != "APPROVED" or reader.request(path + "/history") != history:
                raise RuntimeError("Expense or audit changed after restart.")
            print("4. 重启服务后，审批结果和三条审计记录仍在，演示通过。")


if __name__ == "__main__":
    main()
