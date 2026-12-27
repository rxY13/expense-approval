# API 实操 · 提交一笔交通费

本文使用首轮修复版的默认 H2 配置。示例展示预期行为，实际运行记录见 [首轮测试报告](TEST_REPORT.md)。

准备两个终端，都进入含 `pom.xml` 的 `expense-approval` 目录。先完成一次 `mvn clean verify`。若刚跑过根目录的自动演示，可直接启动服务。

## 1. 启动并保留数据

在终端 A 执行下列命令，让它保持运行。默认监听 `127.0.0.1:8081`。启动日志会显示本轮的 `alice`、`bob` 、`manager` 与 `manager2` 临时密码，请勿截图公开。

```shell
java -jar target/expense-approval-0.1.0.jar
```

## 2. 创建、提交、审批并查历史

在终端 B 执行 `python -X utf8` 进入交互模式。先逐行执行前四行，按提示输入密码，再执行其余几行。输入密码时终端通常不显示字符。

```python
from getpass import getpass
from demo import Client
alice = Client(8081, "alice", getpass("Alice password: "))
manager = Client(8081, "manager", getpass("Manager password: "))

draft = alice.request("/expenses", {"amount": "32.50", "description": "交通费"}, expected=201)
path = "/expenses/" + str(draft["id"])
pending = alice.request(path + "/actions/submit", {"version": draft["version"]})
print(path, pending["status"], pending["version"])
approved = manager.request(path + "/actions/approve", {"version": pending["version"], "comment": "票据已核对"})
print(approved["status"], approved["version"])
print(manager.exchange(path + "/actions/reject", {"version": pending["version"], "comment": "旧版本"})[0])
print([e["operation"] for e in alice.request(path + "/history")])
```

应看到待审版本 1、批准版本 2、冲突码 409 和 `['CREATE', 'SUBMIT', 'APPROVE']`。记下第一行的路径。这里按先后顺序发请求，真正的并发检查见 [实测报告](TEST_REPORT.md)。

## 3. 可选练习 · 验证错误不会推进状态

在原 Python 会话内为第二张单据运行下列示例。用 `exchange` 可以直接读取 HTTP 状态码。第一次提交时故意传入字符串版本号，随后用正确的整数版本提交。员工无权自批，经理驳回必须提供文字理由。

```python
second = alice.request("/expenses", {"amount": "8.50", "description": "公交车票"}, expected=201)
other = "/expenses/" + str(second["id"])
print(alice.exchange(other + "/actions/submit", {"version": "0"})[0])  # 400
alice.request(other + "/actions/submit", {"version": 0})
print(alice.exchange(other + "/actions/approve", {"version": 1})[0])  # 403
print(manager.exchange(other + "/actions/reject", {"version": 1, "comment": False})[0])  # 400
print([e["operation"] for e in alice.request(other + "/history")])  # CREATE、SUBMIT
manager.request(other + "/actions/reject", {"version": 1, "comment": "缺少票据"})
print(alice.request(other)["status"])  # REJECTED
```

## 4. 重启再读第一张单据

在终端 A 按 Ctrl+C，等进程结束，在**同一目录**再次执行启动命令。在终端 B 保留原来的 Python 会话，使用新密码重新创建客户端。若重开了 Python，请先重新导入上面的两个类或函数，并将 `path` 设为刚才打印的路径。

```python
alice = Client(8081, "alice", getpass("New Alice password: "))
print(alice.request(path)["status"])
print([e["operation"] for e in alice.request(path + "/history")])
```

预期仍是 `APPROVED` 和原三条记录。手动启动的 H2 文件留在当前目录的 `data/` 下。自动演示另用临时目录，结束后清理。结束操作时在终端 B 执行 `exit()`，在终端 A 按 Ctrl+C。

## 允许的输入

金额范围为 0.01 至 9999999999.99，最多两位小数。允许十进制字符串和 JSON 数字。版本必须是 JSON 非负整数，例如 `0`，不要写成 `"0"` 或 `0.0`。描述必须是非空白字符串，最长 200 个字符。审批意见可省略或传 null，驳回时必须提供非空白文本，最长 400 个字符。两类文本不接受 NUL 字符。请求只发送一个 JSON 对象，不要重复字段或附加单据所有者、状态等服务端字段。格式不合法时返回 400。

## HTTP 请求速查

`Client` 自动加上 `http://127.0.0.1:8081/api` 前缀和 Basic 认证。直接用其他 HTTP 客户端时，每位用户先发送 `GET /api/csrf`，保留响应 Cookie，写请求带上该响应 `headerName` 指定的标头，值取 `token`，并设置 `Content-Type: application/json`。不同用户各自维护会话。

| 请求 | 请求体或用途 | 成功结果 |
|---|---|---|
| `POST /api/expenses` | `{"amount":"32.50","description":"交通费"}` | 201，含新单号与版本 0 |
| `POST /api/expenses/{id}/actions/submit` | `{"version":0}` | 200，SUBMITTED |
| `GET /api/expenses?status=SUBMITTED&limit=25&after=0` | 按权限查待审单，下一页把 `nextAfter` 传给 `after` | 200，含 items 与 nextAfter |
| `POST /api/expenses/{id}/actions/approve` | `{"version":1,"comment":"票据已核对"}` | 200，APPROVED |
| `POST /api/expenses/{id}/actions/reject` | `{"version":1,"comment":"缺少发票"}` | 200，REJECTED |
| `GET /api/expenses/{id}` | 读取当前状态与版本 | 200，单据详情 |
| `GET /api/expenses/{id}/history` | 按版本查看审计 | 200，历史数组 |

把 `{id}` 换成创建响应中的真实单号。同一次提交只能成功审批一次。要体验驳回，创建并提交一张新单，再直接执行驳回。金额至少 0.01，最多两位小数。驳回理由不能为空。

| 返回码 | 优先检查 |
|---|---|
| 400 | 金额、版本格式或驳回理由是否有效 |
| 401 | 读取时是否漏带认证，或仍在使用重启前的密码 |
| 403 | 写请求的 CSRF 令牌与 Cookie 是否对应，当前角色是否有权执行该动作 |
| 404 | 单号是否存在，当前用户能否查看该单据 |
| 409 | 重新获取单据，核对版本和当前状态后再决定下一步 |

## 撤回、修改与重试

本人向 `POST /api/expenses/{id}/actions/withdraw` 发送 `{"version":1}`，待审单回到草稿 v2。
向 `POST /api/expenses/{id}/actions/revise` 发送 `{"version":2,"amount":"55.00","description":"重新核对车费"}`，替换草稿或已驳回单据的金额和描述，生成草稿 v3。再次提交得到 v4。审批人持旧版本 v1 操作会收到 409。草稿对审批人不可见。

所有写接口均可选传 `Idempotency-Key`，长度为 1 至 128，允许 ASCII 字母、数字和 `._:-`。同一账号、角色、操作、单号和相同解析后参数可重放第一次成功的响应。相同账号改用其他参数重用该键返回 409。失败回滚不占用键。演示库保留请求与响应，尚未设置过期清理。

金额范围为 0.01 至 9999999999.99，禁止指数、符号、额外空白和多余前导零。描述和意见禁止控制字符与格式字符。会话闲置 15 分钟后重新获取 CSRF 令牌，切换账号请使用独立 Cookie。锁冲突或超时可能返回 409 或 503，应查询最新版本再决定是否重试。

## 本地 PostgreSQL 验证

把 `initdb`、`pg_ctl`、`psql`、Java 17 以上版本加入 PATH。先执行 `mvn clean verify`，在项目根目录运行 `python -X utf8 -m scripts.pg_business`。该命令创建临时库，运行双 JVM 业务与三种隔离级别的竞争测试，再重启核对数据。请使用可启动 PostgreSQL 的普通账号。
