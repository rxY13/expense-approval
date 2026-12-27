# 报销审批 API

当两个经理窗口同时对一张报销单点下“批准”和“驳回”，最后该记录哪一个决定？这个 Java 后端用数据库的条件更新选出唯一成功的请求，再把状态和审计放进同一事务。失败方收到 HTTP 409，可以重新查看单据。

Java 17 · Spring Boot 3.5.16 · Spring Security · JDBC · H2

**Windows 本地复验通过全部 28 项 H2 测试和重启演示。** 新增用例覆盖审批人自审、CSRF 会话归属、金额和文本边界、审计一致性、撤回与审批竞争、重新提交后的旧版本冲突以及并发幂等重试。此前的 [13 项业务复验](BUSINESS_REGRESSION.md) 和 [首轮 21 项测试](TEST_REPORT.md) 保留为历史记录。

这是一个 AI 协作的实习练习项目，使用虚构账号和数据。应用仅监听本机。v2 是作品版本，Maven 构建版本仍为 `0.1.0`。

[API 实操](API.md) · [实测报告与复现](TEST_REPORT.md) · [面试练习](INTERVIEW.md)

## 本地运行

克隆仓库后，在含 `pom.xml` 的项目根目录执行构建和演示。

下面的两条命令在含 `pom.xml` 的目录执行。准备完整 JDK 17、Maven 3.9+ 和 Python 3.9+。首次构建需联网下载 Maven 依赖。Python 演示只使用标准库。默认 H2 路径无需安装 PostgreSQL。

```shell
mvn clean verify
python -X utf8 demo.py
```

Windows 若只有 Python 启动器，用 `py -3` 代替 `python`。Linux 可用 `python3`。

1. Maven 启动实际 HTTP 服务，运行 H2 集成测试。检查 `Tests run: 28, Failures: 0, Errors: 0, Skipped: 0` 和 `BUILD SUCCESS`。
2. 演示创建草稿、提交、批准，检查旧版本请求返回 409，再重启进程读取审批结果和三条历史。演示退出后清理临时文件。

**想保留自己的演示数据**，构建后在当前目录运行下面一行。启动终端会输出临时密码。按 Ctrl+C 停止，再从同一目录启动，使用新密码登录。H2 文件保存在 `./data/`，默认服务地址为 `http://127.0.0.1:8081`。[按示例写入并读回交通费](API.md)。

```shell
java -jar target/expense-approval-0.1.0.jar
```

## 本机演示的权限边界

演示仅允许绑定 127.0.0.1。应用使用 Spring Security 的内存账号、HTTP Basic 与 CSRF 防护。服务从当前认证账号读取身份与角色，忽略客户端自报的身份标头。访问报销资源需要员工或审批者两种角色中的一种，同时具备两种或两种都没有时拒绝访问。演示口令会在启动终端输出，勿转发端口、公开日志或用于生产认证。

请求体仅允许 [API 文档](API.md) 中列出的字段。金额允许十进制字符串或 JSON 数字。版本必须是非负 JSON 整数，描述和审批意见使用文本。重复字段、未知字段或附加的第二段 JSON 会返回 400。

## 首次提交的三个版本

| 版本 | 状态 | 谁能推进 | 对应审计 |
|---|---|---|---|
| 0 | DRAFT 草稿 | 创建草稿的员工可提交 | CREATE |
| 1 | SUBMITTED 待审 | 经理批准或填写理由驳回 | SUBMIT |
| 2 | APPROVED 已批准或 REJECTED 已驳回 | 批准后结束，驳回后本人可修改 | APPROVE 或 REJECT |

员工只能查看本人的单据。经理能查看当前非草稿的单据，不能代员工创建或提交。员工审批自己的单据返回 403，读取别人的单据返回 404。写操作同时要求认证、会话 Cookie 和 CSRF 令牌。

## 为什么只会有一个决定

本人可以撤回待审单，也可以修改草稿或已驳回的单据。每次操作都增加版本号并追加审计，详见 [API](API.md)。

客户端把看到的版本发给服务。即使两个请求同时读到版本 1，数据库写入时还会检查一次旧状态与版本。

```sql
UPDATE expense SET status = ?, version = version + 1, updated_at = ?
WHERE id = ? AND status = ? AND version = ?
```

第一个成功提交的事务把版本改成 2。后一个请求若已读到旧版本，其更新将匹配不到行。若它在提交后才读取，版本检查会提前拒绝。两条路径都返回 409。

- `ExpenseService.apply()` 在同一事务中更新状态和插入审计。审计插入失败时，状态更新也回滚。审计表按单号与版本组成联合主键。
- 历史由应用追加，没有编辑接口。拥有数据库管理权限的人仍可能改写记录。
- 金额使用 `BigDecimal` 和 `DECIMAL(12,2)`，按单一币种处理。

## PostgreSQL 验证状态

Windows 本地使用 JDK 21 和 PostgreSQL 17.12，按 [API 指南](API.md) 运行 `python -X utf8 -m scripts.pg_business`。两个 JVM 并行启动，在 READ COMMITTED、REPEATABLE READ 和 SERIALIZABLE 下分别测试同版本的批准与驳回。每轮均观察到两个 UPDATE 同时等待，放锁后返回一次 200 和一次 409，历史仅追加一条。单独保持行锁至超时时返回 503。

两条分页查询均使用预期索引。应用和数据库重启后，3 张单据和 9 条历史的 SQL 与 HTTP 快照均与重启前一致。撤回、修改和幂等重试由 H2 集成测试覆盖。

## 阅读顺序

| 文件 | 先看什么 |
|---|---|
| [ExpenseApi.java](src/main/java/dev/portfolio/expense/ExpenseApi.java) | 请求字段、认证身份、路径与参数校验 |
| [JsonConfig.java](src/main/java/dev/portfolio/expense/JsonConfig.java) | JSON 版本与文本字段的类型规则 |
| [SecurityConfig.java](src/main/java/dev/portfolio/expense/SecurityConfig.java) | 临时账号、本机绑定与写请求防护 |
| [ExpenseService.java](src/main/java/dev/portfolio/expense/ExpenseService.java) | 权限、状态流转、条件更新与事务 |
| [schema.sql](src/main/resources/schema.sql) | 单据、审计、幂等请求三张表及分页索引 |
| [ExpenseApiTest.java](src/test/java/dev/portfolio/expense/ExpenseApiTest.java) | H2 的 HTTP 与事务测试 |
| [postgres_demo.py](postgres_demo.py) | PostgreSQL 双进程演示及复验共用的辅助函数 |

验证范围限本地演示。未开展多机容灾、性能压测、历史数据迁移或生产部署。仓库内提供了 [CI 配置](.github/workflows/ci.yml)。此处记录的是本地实测，远程状态请以仓库 Actions 页面为准。请勿提交运行数据库、临时口令或完整应用日志。
