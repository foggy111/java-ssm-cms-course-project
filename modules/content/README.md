# 文章与审核（模块 C）

让文章经过审核后发布，并保证读者只能查到自己有权看的内容。本模块负责 `cms_article`、`cms_review_record`，以及从草稿、提交、退回、通过、发布、下架到读者检索的完整流程。

## 交付物

- [建表 SQL](../../db/init/003-content.sql)（在 D 的 `001-platform.sql` 之后执行；合入 A/B 后按 `002-identity.sql` → `002-taxonomy.sql` → `003-content.sql` 的顺序初始化。外键先以注释形式预留，避免单独执行 003 时因缺少 `sys_user` / `cms_category` / `lab_type` 失败）
- 模块代码 `src/main/java/edu/course/lab/cms/content/`（entity / mapper / spi / service / controller）
- 测试放在 `cms-app/src/test/java/edu/course/lab/cms/content/`（单元 + MockMvc + 真实 MySQL 集成），与 B、D 把 HTTP / 集成测试放在 cms-app 的做法一致
- 本文档（含状态机、权限标识、接口清单、与 A/B 对齐说明和验证记录）

## 状态机

```mermaid
stateDiagram-v2
    [*] --> DRAFT: 新增草稿
    DRAFT --> IN_REVIEW: 提交审核
    IN_REVIEW --> APPROVED: 审核通过
    IN_REVIEW --> RETURNED: 审核退回
    RETURNED --> IN_REVIEW: 修订后重提
    APPROVED --> PUBLISHED: 发布
    PUBLISHED --> OFFLINE: 下架
    DRAFT --> [*]: 逻辑删除
    RETURNED --> [*]: 逻辑删除
    IN_REVIEW --> [*]: 逻辑删除
    APPROVED --> [*]: 逻辑删除
    OFFLINE --> [*]: 逻辑删除
```

- 仅作者可编辑自己的 `DRAFT` 或 `RETURNED` 稿件；已进入审核或已发布的稿件不可直接改正文。
- 状态更新一律使用「文章 ID + 原状态」联合条件（CAS）。条件不匹配时返回 409 `ARTICLE_STATUS_CONFLICT`，用于拦截重复提交、重复审核和并发发布。
- 编辑和删除也按「文章 ID + 作者 + 原状态」更新。直接 `updateById` 会把读到的旧状态写回去，而且 MyBatis-Plus 默认 `NOT_NULL` 策略不会把 null 字段写回数据库：定向通报改成全体可见时，`target_lab_type_id` 必须在 SQL 里显式写成 NULL。删除若在读到草稿之后文章已被发布，CAS 影响行数为 0，返回 409，不会把已发布稿件逻辑删除。
- 已发布文章必须先下架再删除；删除走 MyBatis-Plus `@TableLogic`（`deleted`：0 未删 / 1 已删）。手写 SQL 显式加 `deleted = 0`。
- 审核通过或退回时，文章状态与 `cms_review_record` 在同一事务中写入。
- 批量发布先校验每一篇的状态、分类可发布性和目标实验室类别；任一失败则本批次全部回滚。

## 权限标识（以 A 为准）

共享草案原文使用点号（`article.submit`），但 A 的 PR #3 实际落地为冒号，且指导书示例也是 `article:create`、`article:review`、`article:publish`。C 以 A 为准，因为权限标识由 A 负责维护。

| 权限标识 | READER | AUTHOR | REVIEWER | ADMIN | 本模块用途 |
| --- | --- | --- | --- | --- | --- |
| `article:create` | | ✔ | | | 新增、编辑自己的草稿/退回稿、删除（已发布须先下架） |
| `article:submit` | | ✔ | | | 将草稿或退回稿提交审核 |
| `article:review` | | | ✔ | | 对待审核稿件退回或通过 |
| `article:publish` | | ✔ | | | 单篇/批量发布，以及下架 |

说明：A 的管理员角色**没有** `article:*`，审核员只有 `article:review`。C 不在本模块里放宽或改写这套矩阵。A 的 `CurrentUserProvider` / `@RequiresPermission` 尚未合入 main，本模块在 Controller / Service 入口自行读取 `CurrentUserProvider`（`ObjectProvider` 可选装配，与 B、D 相同）：无会话或无 Provider 时 401 `UNAUTHENTICATED`，已登录但缺权限时 403 `FORBIDDEN`。合入 A 后仍保持这套校验，便于在 A 的切面生效前独立验收。

## 可见性规则

读者端列表、搜索和详情共用同一组条件，只返回同时满足以下条件的文章：

1. 未软删除，且状态为 `PUBLISHED`
2. 分类有效：所选分类及其全部祖先都存在且启用（语义对齐 B 的 `CategoryQueryService.isPublishable` / `effectiveCategoryIds`）
3. 范围匹配：
   - `visibility = ALL`：全体**已登录**用户可见
   - `visibility = LAB_TYPE`：仅当 `target_lab_type_id` 与当前用户 `labTypeId` 一致时可见（机电类通报对其他类别不可见）
4. 详情对不可见或未发布稿件统一返回 404 `ARTICLE_NOT_FOUND`，不泄露稿件是否存在

未登录访问读者接口返回 401。读者检索支持关键词（标题/正文）、分类（含有效子孙）、发布时间区间、分页和排序（默认 `published_at DESC, id DESC`）。

## 对外接口

路径变量一律写全名（例如 `@PathVariable("articleId")`），因为父工程未开启 `-parameters`。

读者（需登录）：

| 方法与路径 | 说明 | 未登录 | 其他失败 |
| --- | --- | --- | --- |
| `GET /api/articles` | 可见文章分页检索，查询参数 `keyword`、`categoryId`、`from`、`to`、`page`、`size` | 401 | 参数校验 400 |
| `GET /api/articles/{articleId}` | 可见文章详情 | 401 | 不可见或未发布 404 |

管理端：

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `POST /api/admin/articles` | `article:create` | 新增草稿 |
| `PUT /api/admin/articles/{articleId}` | `article:create` | 编辑自己的草稿或退回稿 |
| `DELETE /api/admin/articles/{articleId}` | `article:create` | 逻辑删除；已发布须先下架 |
| `GET /api/admin/articles` | 任一 `article:*` | 管理端列表；仅有 create/submit 时只看自己的稿件 |
| `GET /api/admin/articles/{articleId}` | 任一 `article:*` | 管理端详情；作者只能看自己的稿件 |
| `POST /api/admin/articles/{articleId}/submit` | `article:submit` | 提交审核 |
| `POST /api/admin/articles/{articleId}/review` | `article:review` | 通过或退回，body 含 `result`、`reason` |
| `POST /api/admin/articles/{articleId}/publish` | `article:publish` | 单篇发布，发布前复核状态与分类 |
| `POST /api/admin/articles/publish-batch` | `article:publish` | 批量发布，一篇失败整批回滚 |
| `POST /api/admin/articles/{articleId}/offline` | `article:publish` | 下架 |

时间查询参数与 D 的审计接口一致：UTC 本地时间 `yyyy-MM-dd'T'HH:mm:ss`，可带 1 至 6 位小数秒，不接受 `Z` 或偏移量。成功响应 `code: "OK"` + `message` + `data`；分页 `data` 为 `PageResult(items, page, size, total)`。

## 与 A、B 的 SPI 对齐（合入前不增加 Maven 依赖）

A、B 的 PR 尚未合入 main。content 模块只依赖 `cms-platform`，**不**引入 identity / taxonomy，避免主代码引用那些 PR 里的类导致当前工程无法编译。

本模块在 `edu.course.lab.cms.content.spi` 自行定义语义对齐的接口：

- `CategoryCatalog.findById` / `isPublishable` / `effectiveCategoryIds`：对齐 B 的 `CategoryQueryService`（不含 `tree`，C 不维护分类树）
- `LabTypeCatalog.isValid(Long)`：对齐 A 的 `LabTypeService.isValid`（`null` 视为未指定，合法；定向通报在发布前还要求目标类别非空且有效）

默认实现用 JDBC 直接查询 `cms_category` / `lab_type`（表缺失时不会在启动阶段失败，只在真正访问时由业务返回错误）。另外提供一个仅在 classpath 上已有 A/B 类时才注册的适配器（反射查找 `CategoryQueryService` / `LabTypeService`，主代码不引用这些类名），合入后优先走 A/B 的服务。

B 期望 C 实现 `edu.course.lab.cms.taxonomy.service.CategoryArticleReference#countByCategoryId`，供删除分类前检查引用。C **不会**在 content 包里复制一份同名接口（合入会冲突）。本模块提供 `edu.course.lab.cms.content.support.ArticleCategoryUsage#countByCategoryId`；合入 B 后由适配器在接口存在时把该 Bean 注册为 `CategoryArticleReference`，或由 D/C 补上一行 `implements CategoryArticleReference`。

## 审计接入

审核通过、退回、发布、下架成功时，在业务事务内调用 `AuditService.recordSuccess`（`propagation = MANDATORY`），动作用 `AuditConstants.ACTION_APPROVE` / `ACTION_RETURN` / `ACTION_PUBLISH` / `ACTION_OFFLINE`，对象类型 `TARGET_ARTICLE`。业务回滚时成功审计一并回滚。失败时在业务事务结束后调用 `recordFailure`。批量发布只有在异常里能定位到具体文章时，才把 `target_id` 记成那一篇；重复 ID 这类请求错误不会记到批次中的第一篇。若失败记录本身写入失败，则记录服务端日志并保留原业务异常。

## 给 D / A / B 的知会

1. `docs/deploy.md` 初始化顺序建议追加：`SOURCE db/init/002-identity.sql`、`SOURCE db/init/002-taxonomy.sql`、`SOURCE db/init/003-content.sql`。003 可单独执行（未加外键）；演示稿件见同目录的演示 SQL，需在 A/B 演示数据之后导入。
2. 权限标识请以 A 的冒号形式为准（`article:create` 等），不要再用草案中的 `article.submit`。
3. 合入 A 后，C 使用已有的 `CurrentUserProvider` 与 `LabTypeService.isValid`（适配器会优先委托）。
4. 合入 B 后，发布与读者过滤使用 `CategoryQueryService`；删除分类前可通过 `CategoryArticleReference` 前置检查。若仍希望用外键兜底，可在联调时把 003 里注释掉的 FK 打开。
5. 本模块不修改 platform / identity / taxonomy 主代码，也不改父 POM；cms-app 只增加 C 的测试。

## 设计说明与已知坑

- 路径变量必须写 `@PathVariable("articleId")`，父工程未开 `-parameters`。
- 时间字段 UTC；`createdAt` INSERT fill，`updatedAt` INSERT_UPDATE fill，与平台 `TimestampFillHandler` 一致。
- 单独初始化 003 时不加指向 `cms_category` / `lab_type` / `sys_user` 的外键，以免 A/B 未合入时建表失败。列已预留，SQL 内用注释给出合入后可追加的约束。
- 集成测试使用独立库（例如 `lab_safety_cms_c_test`），不写入用户作业用的 `test` 库；测试结束清理本模块插入的数据。
- 默认实现不依赖 A/B 的类；本地验证分类/类别时，集成测试会自建最小的 `cms_category` / `lab_type`。

## 调试中核对过的边界

这些点是对着当前实现写测试之后确认的，不是事先假定要改的清单。

- 服务层与接口注解对齐，避免绕过 Controller 时规则不一样：空白标题、空白正文、未填可见范围返回 400；标题先去掉首尾空白再校验长度，上限 200，与 `cms_article.title` 一致。审核结果缺失不再被当成退回；退回仍必须有非空白理由；理由超过 500 返回 `REVIEW_REASON_TOO_LONG`。
- 读者关键词里的 `%`、`_`、`\` 按字面量匹配，查询 SQL 使用 `LIKE ... ESCAPE '\\'`。分页 `size` 沿用平台 `PageQuery` 的 1 到 100，超出返回 `VALIDATION_FAILED`。开始时间等于或晚于结束时间返回 `INVALID_TIME_RANGE`。没有实验室类别的登录用户只能看到 `visibility = ALL` 的已发布文章。
- 纯空白的退回理由、定向通报缺类别、全体可见却带目标类别，原来就会被拒绝。这次只补了测试，没有改这些规则。

## 验证记录

2026-11-29，本机 Microsoft OpenJDK 17.0.20.1、Maven 3.9.6、MySQL 8.0（Windows 服务 MySQL 正在运行）。集成测试使用独立库 `lab_safety_cms_c_test`，已执行 `001-platform.sql` 与 `003-content.sql`，未写入用户作业用的 `test` 库。

- `mvn clean verify`（不设置 `CMS_VERIFY_MYSQL`）：31 项运行通过，1 项跳过（D 的 `AuditMySqlTest`）。其中模块 C 单元/接口测试 13 项全部通过，D 原有测试保持全绿。
- `CMS_VERIFY_MYSQL=true mvn clean verify`：32 项全部通过，包含 C 的 `ArticleMySqlTest` 与 D 的 `AuditMySqlTest`。

`ArticleMySqlTest` / 单元测试覆盖的验收场景：

- 退回后修改并重新提交，随后审核通过
- 重复审核返回 409 `ARTICLE_STATUS_CONFLICT`
- 批量发布时一篇未审核通过，整批不落库、已通过稿件保持 `APPROVED`
- 下架后读者列表、搜索、详情三个入口均不可见（详情 404）
- 机电类定向通报在列表、搜索、直达详情中对其他实验室类别均不可见（详情 404）
- 仅作者可编辑自己的草稿或退回稿；已发布文章删除前必须先下架
- 发布成功审计在业务事务回滚后不会留下 `SUCCESS` 记录；重复审核会在事务外写入 `FAILURE`

演示稿件见 [003-content-demo.sql](../../db/init/003-content-demo.sql)：虚构的《关于加强数控机床防护与用电检查的通报》，合入 A/B 演示数据后导入，面向机电类（`target_lab_type_id = 1`，分类 106）。

2026-12-07，在 `c/content` 之上核对并发写入、服务层校验和失败审计。不设置 `CMS_VERIFY_MYSQL`。`mvn verify`：50 项里 48 项通过，2 项跳过（`ArticleMySqlTest` 与 D 的 `AuditMySqlTest`）。其中模块 C 单元/接口测试 31 项通过。本次补上的回归包括：编辑 CAS 与清空目标类别、删除 CAS、空白标题/正文/可见范围、缺失审核结果、超长标题和理由、重复 ID 不记失败审计、关键词通配符、分页上下限、时间区间和无实验室类别读者。
