# PRD：消息通知中心（完整版）

- 版本：V1.0（自包含完整版，含多线程 / AOP / 拦截器工程实践设计）
- 日期：2026-11-29
- 定位：⭐⭐⭐（新表设计、批量写入、唯一索引防重；AOP 解耦、线程池异步与并发 fan-out、拦截器限流）
- 分工：需求文档 + 前端由 AI 完成（**前端已交付，契约冻结，后端实现期间前端零改动**）；后端由本人实现

---

## 1. 背景与目标

评论 / 点赞功能已上线，但用户感知不到"谁回复了我、谁赞了我、我关注的人发了什么"。本需求建立站内消息体系：

1. 互动发生时自动生成通知（回复、点赞、评论笔记、关注广播）；
2. 通知列表可查看、可筛选、可标已读；
3. 未读数支撑导航栏红点；
4. 通知生成与业务主流程解耦（AOP）、异步化（线程池）、广播并发化（分片 fan-out）；
5. 接口有按用户限流防护（拦截器）。

## 2. 用户故事

| # | 故事 | 功能 |
|---|---|---|
| U1 | 我收到回复/点赞/评论后，消息页能看到"谁、在哪个笔记、对我说了什么" | F1 F2 |
| U2 | 未读消息在入口和 tab 上显示红点数字 | F3 |
| U3 | 点开消息跳转到对应笔记 | F2 |
| U4 | 单条已读 / 一键全部已读 | F4 |
| U5 | 同一个人反复赞又取消再赞同一条评论，不会被重复轰炸 | F5 |
| U6 | 我关注的博主发新笔记，我会收到一条更新通知 | F6 |
| U7 | 有人刷接口不会把服务打垮 | F7 |

## 3. 功能需求

### F1 通知生成（写路径）

通知类型 `type`：

| type | 含义 | 触发点 | 收件人 |
|---|---|---|---|
| 1 | 回复了我的评论 | `addComments` 且 `answerId != 0` | 被直接回复那条（answer）的作者 |
| 2 | 点赞了我的评论 | `likeComment` 的点赞分支（取消不生成） | 被赞评论的作者 |
| 3 | 评论了我的笔记 | `addComments` 且 `answerId == 0` | 笔记作者 |
| 4 | 关注的博主发布了新笔记 | `saveBlog` 成功后 | 博主的全部粉丝（广播） |

通用规则：
- 自己对自己互动不生成通知（actor == 收件人时跳过）；
- 生成动作**异步**执行（§6），业务接口不等通知落库；
- 业务失败（Result.success=false）不生成通知。

### F2 通知列表

- 时间倒序分页，每页 10 条；支持按 type 筛选（空=全部）；
- 每条展示：触发人昵称头像、动作文案、内容快照、笔记标题、相对时间、已读状态；
- 点击跳 `blog-detail.html?id={blogId}&comment={commentId}` 并单条已读；
- 实现采用"单表分页 + 批量 IN + 并行装配"（§4.2），不用大 JOIN。

### F3 未读数

- 返回各 type 未读数 + total，供红点与 tab 角标使用；
- Redis Hash 缓存，miss 回源 GROUP BY 重建（§5）。

### F4 标记已读

- `ids` 数组批量已读；`all=true` 全量已读；
- SQL 必须带 `user_id` 条件防越权。

### F5 防重与撤销

- 唯一索引保证同一 (收件人, 触发人, 目标对象, type) 只有一条通知；
- 取消点赞：删除对应**未读**通知（已读保留，历史不篡改）；
- 已读后被重复触发：旧通知复活为未读（`ON DUPLICATE KEY UPDATE`）。

### F6 关注广播（写扩散 fan-out）

- 博主发笔记 → 每位粉丝一条 type=4 通知，内容快照 = 笔记标题；
- 粉丝数无上限，**必须分片并发写入**（§6.3），发笔记接口耗时与粉丝数无关；
- 重发幂等（唯一索引 + ON DUPLICATE）；
- 大 V 推拉结合为选做进阶（§6.5 留桩）。

### F7 接口限流

- 按登录用户 + 分钟桶计数，超限返回 `success=false` + 提示文案（HTTP 仍 200，前端契约不变）；
- 仅拦截 `/notification/**`。

## 4. 数据库设计

### 4.1 新表 `tb_notifications`

```sql
CREATE TABLE tb_notifications (
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id        BIGINT UNSIGNED NOT NULL COMMENT '收件人（被通知的人）',
    source_user_id BIGINT UNSIGNED NOT NULL COMMENT '触发人',
    type           TINYINT UNSIGNED NOT NULL COMMENT '1回复我的评论 2点赞我的评论 3评论了我的笔记 4关注广播',
    blog_id        BIGINT UNSIGNED NOT NULL COMMENT '所在笔记，用于跳转',
    comment_id     BIGINT UNSIGNED NOT NULL COMMENT '通知关联的目标对象id：type1/2=评论id，type3=一级评论id，type4=笔记id。不可为NULL（见4.4坑）',
    content        VARCHAR(255) DEFAULT NULL COMMENT '触发内容快照（回复/评论内容或笔记标题，截断255）',
    status         TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '0未读 1已读',
    create_time    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_notify (user_id, source_user_id, comment_id, type),
    KEY idx_user_status_time (user_id, status, create_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '消息通知表';
```

设计说明：
1. **冗余 `content` 快照**：列表不联评论表取原文（评论被删通知仍在）；牺牲一致性换查询简单与历史留存；
2. **`uk_notify`** 防同人同目标重复通知；注意其中 `comment_id` 必须 NOT NULL——MySQL 唯一索引里 NULL 与 NULL 不互斥，可空则防重失效（type=4 填 blogId 正是为此）;
3. **`idx_user_status_time`** 覆盖列表查询 `WHERE user_id=? [AND status=?] ORDER BY create_time DESC` 的最左前缀；`blog_id` 不参与 WHERE，不建索引;
4. 类型全部 `unsigned`、时间列 `TIMESTAMP DEFAULT CURRENT_TIMESTAMP`，与库内既有表（tb_blog_comments 等）风格对齐。

### 4.2 列表查询：单表分页 + 批量 IN + 并行装配

```java
// ① 单表分页（走 idx_user_status_time；ORDER BY 带 id 兜底保证同秒分页稳定）
Page<Notification> page = notificationMapper.selectPage(
        new Page<>(current, 10),
        new QueryWrapper<Notification>()
                .eq("user_id", userId)
                .eq(type != null, "type", type)
                .orderByDesc("create_time").orderByDesc("id"));
List<Notification> rows = page.getRecords();

// ② 去重收集外键（杜绝 N+1）
Set<Long> actorIds = rows.stream().map(Notification::getSourceUserId).collect(toSet());
Set<Long> blogIds  = rows.stream().map(Notification::getBlogId).collect(toSet());

// ③ 两个独立 IO 并行（必须显式传 notifyExecutor，见 §6.1 坑）
CompletableFuture<Map<Long, User>> actorsF = CompletableFuture.supplyAsync(
        () -> userService.listByIds(actorIds).stream().collect(toMap(User::getId, u -> u)), notifyExecutor);
CompletableFuture<Map<Long, String>> titlesF = CompletableFuture.supplyAsync(
        () -> blogService.listByIds(blogIds).stream().collect(toMap(Blog::getId, Blog::getTitle)), notifyExecutor);
CompletableFuture.allOf(actorsF, titlesF).join();   // 异常为 CompletionException，取 getCause()

// ④ 内存装配 NotificationVO（字段契约见 §7）
```

备选方案对照（知道为什么不用即可）：3 表 JOIN 一条 SQL 查全更简单，但每加展示字段要改 SQL、无法并行；本需求选装配方案以练习批量查询与并行 IO。

### 4.3 未读数 / 已读 / 防重 SQL

```sql
-- 未读数回源（GROUP BY 练习；走 idx 前两列）
SELECT type, COUNT(*) AS cnt FROM tb_notifications
WHERE user_id = #{userId} AND status = 0 GROUP BY type;

-- 批量已读（user_id 条件不可省：防越权）
UPDATE tb_notifications SET status = 1
WHERE user_id = #{userId} AND status = 0
  AND id IN <foreach .../>          -- 全量已读时去掉 IN 子句

-- 单条/批量插入（含广播分片批量 insert）+ 幂等复活
INSERT INTO tb_notifications (user_id, source_user_id, type, blog_id, comment_id, content)
VALUES <foreach collection="list" item="n" separator=",">
       (#{n.userId}, #{n.sourceUserId}, #{n.type}, #{n.blogId}, #{n.commentId}, #{n.content})</foreach>
ON DUPLICATE KEY UPDATE status = 0, update_time = NOW();
```

`ON DUPLICATE` 影响行数语义决定未读缓存动作：1=新插入、2=已读复活（都需失效缓存），0=本就未读无变化（不必失效）。

## 5. Redis 设计

### 5.1 Key 规划（追加到 RedisConstants）

```java
public static final String NOTIFY_UNCOUNT_KEY = "notify:uncount:";  // Hash: field=type, value=count
public static final Long   NOTIFY_UNCOUNT_EXPIRE = 30L;             // 分钟
public static final String NOTIFY_RL_KEY = "notify:rl:";            // 限流: {userId}:{分钟桶}
```

### 5.2 未读数缓存规则（一条纪律统吃所有写场景）

**任何通知状态变化（新增/复活/删除/标已读）→ 直接 DEL 收件人的 `notify:uncount:{uid}`，下次读时回源重建。**

- 不用 HINCRBY 更新：对缓存不存在的用户 HINCRBY 会造出只有单个 field 的**残缺 Hash**，之后 HGETALL 误判命中，其余 type 未读全丢；DEL 无此问题且幂等；
- 广播分片内用 `executePipelined` 批量 DEL（200 个 DEL 一次往返），避免 N 次往返；
- 读路径：`HGETALL` miss → 执行 §4.3 的 GROUP BY → **回写完整 Hash（1/2/3/4 四个 field 都写，缺的写 0）** + 30min TTL；DB 也无记录时同样写全 0 Hash（空值防穿透）；
- total 由服务端对 field 求和后放进响应。

### 5.3 限流 Key

`notify:rl:{userId}:{分钟桶}`：INCR 后仅当 count==1 时 EXPIRE 65s（避免滑动续命）。固定桶算法的边界突刺（交界处可打 2×limit）知道即可，本量级不需要滑动窗口。

### 5.4 不缓存的东西

通知列表本身不缓存（写频高于读频、且每用户视图不同）；isLike 类请求级派生数据本需求不涉及。

## 6. 多线程设计

### 6.1 通知生成池 notifyExecutor

```java
@Bean(destroyMethod = "shutdown")
public ThreadPoolExecutor notifyExecutor() {
    return new ThreadPoolExecutor(4, 8, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200),
            r -> new Thread(r, "notify-" + System.nanoTime()),
            new ThreadPoolExecutor.CallerRunsPolicy());  // 队列满退化为同步：通知不丢，代价是拖慢请求
}
```

- IO 密集型 → 核心线程 > CPU 核数；**有界队列**（无界队列让 max 线程数失效并堆到 OOM）；
- CallerRuns vs Discard（静默丢通知）vs Abort（打断评论）：生成通知选"不丢"；
- 线程命名：jstack 时认得出；
- 任务内必须 try-catch 打日志：线程池默认**静默吞任务异常**。

### 6.2 异步生成流程与 ThreadLocal 陷阱

```
请求线程：业务方法返回 → AOP 切面捕获事件（actorId 等，零 IO）→ 提交任务 → 立即响应用户
池线程：  解析收件人（查 answer 作者 / 笔记作者 / 评论作者 / 粉丝列表）→ 落库 → DEL 未读缓存
```

`UserContent` 是裸 ThreadLocal：**池线程里读它必然 null**。纪律：actorId 在请求线程捕获进不可变事件对象（字段 final），池线程只从事件取数。

### 6.3 广播池 broadcastExecutor 与分片 fan-out（F6 主战场）

```java
@Bean(destroyMethod = "shutdown")
public ThreadPoolExecutor broadcastExecutor() {
    return new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),              // 队列小：广播任务重，快速触发拒绝
            r -> new Thread(r, "broadcast-" + System.nanoTime()),
            new ThreadPoolExecutor.AbortPolicy());     // 广播允许失败记日志补偿，不允许拖住调用方
}
```

- **必须与 notifyExecutor 隔离**：一次万粉广播提交 50 个分片任务，共池会把评论通知、列表装配全挤去排队——一个博主发笔记绑架全站通知。池隔离 = 线程层面的故障域隔离；两池拒绝策略故意不同，取舍写进提交说明；
- 分片骨架：

```java
public void fanoutAsync(Long blogId, Long bloggerId, String title) {
    List<Long> fanIds = followService.query().eq("follow_user_id", bloggerId)
            .list().stream().map(Follow::getUserId).toList();   // 池线程查粉丝，请求线程零负担
    if (fanIds.isEmpty()) return;
    List<List<Long>> shards = partition(fanIds, 200);
    List<CompletableFuture<Integer>> futures = shards.stream()
            .map(shard -> CompletableFuture.supplyAsync(
                    () -> insertShard(bloggerId, blogId, title, shard), broadcastExecutor))  // 返回成功行数
            .toList();
    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
            .whenComplete((v, ex) -> {   // 非阻塞汇总：禁止 join/await 等待
                int ok = futures.stream().mapToInt(f -> f.getNow(0)).sum();
                log.info("广播完成 blog={} 目标={} 成功={}", blogId, fanIds.size(), ok);
                if (ok < fanIds.size()) log.error("广播存在失败分片待补偿 blog={}", blogId);
            });
}
```

- `insertShard`：§4.3 的 foreach 批量 INSERT（type=4，comment_id=blogId）+ 分片内 pipeline DEL 粉丝未读缓存 + try-catch 返回 0；
- 对比练习：用 `CountDownLatch(shards.size())` 写一版汇总，先故意不加超时（分片任务死亡 → 线程永久挂死），再加 `await(3, SECONDS)` 体会差异，最终保留 whenComplete 版。

### 6.4 优雅停机

`destroyMethod = "shutdown"`（等已提交任务跑完）vs `shutdownNow()`（打断）；理解 Spring 关闭时未执行任务默认丢弃的问题。

### 6.5 选做进阶

- **推拉结合**：粉丝数 > 配置阈值（默认 5000）的大 V 不写扩散，type=4 改读时聚合（`tb_follow JOIN tb_blog`）。V2 只留阈值判断桩：超阈值记 warn 跳过；
- **MQ 演进**（思考题）：广播任务进程内池在重启时丢失；量级上来后改为发一条广播事件消息、消费端 `concurrentConsumers=4` 并发分片 insert——MQ 兜丢失、监听容器并发兜堆积。写 200 字对比笔记即可。

## 7. AOP 设计

### 7.1 注解

```java
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Notify { NotifyScene scene(); }

public enum NotifyScene { COMMENT_CREATED, COMMENT_LIKED, BLOG_PUBLISHED }
```

打在 `addComments`、`likeComment`、`saveBlog` 三个方法上。**业务方法体内不出现任何通知代码**——加新通知类型只加注解与切面分支（OCP，引入 AOP 的唯一理由）。

### 7.2 切面

```java
@Aspect @Component @Order(1)   // 跑在事务代理外层：业务方法将来加 @Transactional 时切面看到已提交结果
public class NotifyAspect {
    @Around("@annotation(notify)")
    public Object capture(ProceedingJoinPoint pjp, Notify notify) throws Throwable {
        // COMMENT_LIKED 是 toggle：proceed 前先读 ZSet 快照"之前赞没赞"，才能判断本次方向
        Boolean likedBefore = notify.scene() == NotifyScene.COMMENT_LIKED
                ? zsetScore(commentIdOf(pjp)) != null : null;
        Object result = pjp.proceed();
        if (result instanceof Result r && r.isSuccess()) {
            NotifyEvent event = buildEvent(notify.scene(), pjp, likedBefore);  // 请求线程捕获 actorId/参数，零 IO
            if (event != null) notifyExecutor.execute(() -> sendSafely(event)); // sendSafely 内 try-catch
        }
        return result;
    }
}
```

- **@Around 而非 @AfterReturning**：点赞方向由执行前状态决定，只有 Around 能快照。已知局限：同用户毫秒内并发双击会误判方向，概率可忽略，注释写明；
- `buildEvent` 只做参数提取（如 `CommentDTO.getAnswerId()` 决定 type=1/3）；收件人 DB 查询放池线程；
- `BLOG_PUBLISHED` 事件只带 blogId/bloggerId/title，粉丝查询与分片在池线程（§6.3）；
- 自调用陷阱：同类内部互调不经过代理、注解失效；三个方法都从 Controller 进入，安全，重构时警惕。

## 8. 拦截器设计：RateLimitInterceptor（F7）

### 8.1 层位选择

| 维度 | Filter | HandlerInterceptor | AOP 切面 |
|---|---|---|---|
| 作用层 | Servlet 容器 | SpringMVC，感知 URL 与 Handler | 任意 Bean 方法 |
| 能否感知登录态 | 不能 | 能（前置拦截器已填 ThreadLocal） | 能 |
| 典型用途 | 编码/CORS | 登录校验、**按 URL 限流** | 方法级增强（本需求通知生成） |

限流是"按 URL + 按登录用户"的横切关注点 → 拦截器；通知生成是"按方法注解" → 切面。别混。

### 8.2 实现与注册

```java
public class RateLimitInterceptor implements HandlerInterceptor {
    private final StringRedisTemplate redis;
    private final int limitPerMinute;

    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) throws IOException {
        UserDTO user = UserContent.getUser();
        if (user == null) return true;              // 未登录交给 LoginInterceptor，别越权管
        String key = RedisConstants.NOTIFY_RL_KEY + user.getId() + ":" + (System.currentTimeMillis() / 60_000);
        Long count = redis.opsForValue().increment(key);
        if (count != null && count == 1) redis.expire(key, 65, TimeUnit.SECONDS);
        if (count != null && count > limitPerMinute) {
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write("{\"success\":false,\"errorMsg\":\"操作太频繁，请稍后再试\"}");
            return false;                           // HTTP 200：前端 common.js 走 errorMsg 提示，契约不变
        }
        return true;
    }
}

// WebConfig.addInterceptors：
registry.addInterceptor(new RateLimitInterceptor(stringRedisTemplate, 30))
        .addPathPatterns("/notification/**").order(2);
// 顺序硬约束：0=RedisInterceptor(填ThreadLocal) → 1=LoginInterceptor(鉴权) → 2=限流(需要userId且拦已登录刷接口)
```

拦截器是 `new` 出来的非 Bean：依赖走构造器注入（照 RedisInterceptor 写法），别在拦截器里 @Autowired 字段。

## 9. 接口清单（前端已按此契约交付，冻结）

| 方法 | 路径 | 参数 | 返回 |
|---|---|---|---|
| GET | `/notification/page` | `current` 必填，`type` 可选（空=全部） | Page 结构：records/total/current/pages |
| GET | `/notification/unread` | — | `{"1":n,"2":n,"3":n,"4":n,"total":n}` |
| PUT | `/notification/read` | body `{"ids":[..]}` 或 `{"all":true}` | `Result.ok(影响行数)` |

NotificationVO 字段（勿改名）：`id, type, status, createTime, sourceUserId, sourceNick, sourceIcon, blogId, blogTitle, commentId, content`。

前端现状：`notifications.html`（tab 角标/卡片/分页/全部已读/mock 模式）、info.html 入口红点、footer 消息 tab 红点均已交付；type=4 在"全部"tab 走 fallback 文案，total 含 type=4，零改动成立。可选一行优化：ACTION_TEXT 加 `4:"发布了新笔记"`。

## 10. 验收清单

功能与数据：
- [ ] 建表 SQL 执行通过；唯一索引、联合索引就位；comment_id NOT NULL
- [ ] A 回复 B 的评论 → B 收 type=1（昵称/标题/快照正确）；A 一级评论 B 的笔记 → type=3；自互动无通知
- [ ] A 赞 B 的评论 → type=2；取消赞 → B 的未读通知消失；已读后重赞 → 复活为未读；重复赞不重复行
- [ ] 列表 type 筛选、倒序、total/pages 正确；标已读 SQL 带 user_id（构造越权请求验证改不动别人通知）
- [ ] 未读 Hash：miss 重建、全 0 时缓存空值不重复打 DB；标已读后角标同步减少
- [ ] 通知生成异步：发评论后接口立即返回，通知 100~500ms 内出现（最终一致，非 bug）

工程实践：
- [ ] ThreadLocal 实验：池任务里打印 UserContent 得 null，理解后删除
- [ ] 拒绝策略实验：notifyExecutor 临时 core=1/queue=2 连发 10 条评论，日志出现 http-nio-*（CallerRuns）；恢复
- [ ] 异常不静默：临时让 insert 抛异常，确认有 error 日志；恢复
- [ ] grep 确认所有 supplyAsync 显式传 notifyExecutor（无 commonPool 泄漏）
- [ ] 限流：limit=3 连刷第 4 次 toast「操作太频繁」；未登录访问不限流不报错
- [ ] 拦截器顺序：preHandle 内 UserContent 非 null
- [ ] 优雅停机：连发通知后停应用，池内任务执行完再退出

F6 广播专项：
- [ ] A 关注 B，B 发笔记 → A 在"全部"tab 收到 type=4，内容为标题，跳转正常
- [ ] 测试库造 1 万粉丝：发笔记接口仍 <100ms；日志分片数=50；汇总"目标=10000 成功=10000"
- [ ] 池隔离反例：临时共池后发万粉广播+连发评论，评论通知明显变慢；恢复隔离
- [ ] 重发幂等：同 (fan, blogger, blogId, 4) 重跑分片 insert 无重复行
- [ ] 残缺 Hash 反例：临时把 pipeline DEL 改 HINCRBY，缓存不存在的粉丝读未读丢 1/2/3 类型；恢复 DEL
- [ ] 粉丝已读 type=4 后博主再发新笔记：新通知未读、旧通知保持已读
- [ ] CountDownLatch 对比版（选做）：无超时 await + 分片抛异常 → 线程永久阻塞；加超时恢复

前端回归：
- [ ] notifications.html 真机联调：列表/筛选/已读/跳转/mock 全通过；info 与 footer 红点数字正确

## 11. 坑清单

1. `supplyAsync` 忘传 executor → 堵死 ForkJoinPool.commonPool，全 JVM parallelStream 遭殃；
2. 池任务异常默认静默消失：任务内 try-catch 或设 UncaughtExceptionHandler；
3. `join()` 异常是 CompletionException 包装，取 getCause()；
4. ThreadLocal 跨线程必丢：actorId 请求线程捕获进事件对象，池线程禁碰 UserContent；
5. 点赞方向靠 @Around 前置快照 ZSet；@AfterReturning 反推不了；
6. `@Order` 小值在外层：通知切面要在事务代理外，看到已提交结果；
7. 同类自调用绕过代理注解失效；
8. 拦截器非 Bean：构造器注入依赖，字段 @Autowired 不生效；
9. 限流响应保持 HTTP 200 + success=false：改状态码前端会误报"服务器异常"；
10. increment 与 expire 非原子：仅 count==1 设 TTL 可接受，追求原子用 Lua（选做）；
11. ON DUPLICATE 影响行数 1/2/0 决定缓存失效时机，别无脑动作；
12. 有界队列 + CallerRuns = 不丢通知；DiscardPolicy = 默许丢；
13. **唯一索引 NULL 不互斥**：comment_id 可空则 uk 防重失效，type=4 必须填 blogId；
14. **HINCRBY 造残缺 Hash**：未读缓存一律"变化即 DEL"，禁止增量更新不存在的 Hash；
15. **广播禁止 join/await**：发笔记接口等 fan-out = 把粉丝数变成接口耗时；CountDownLatch 版必须带超时；
16. **广播共池 = 全站通知被一个博主绑架**：broadcastExecutor 独立、队列小、Abort 快拒绝 + 补偿日志；
17. 批量 insert 的 foreach 单批 200 行封顶，防单 SQL 过长；
18. 改线程池参数/队列大小无需删任何 MQ 资源，但改 RabbitMQ 队列参数要删队列重建（本需求不涉及 MQ，提醒勿混）。

## 12. 非目标

- 前端任何改动（已交付，契约冻结）
- 通知走 MQ / outbox 表（§6.5 思考题除外）
- WebSocket 实时推送
- 滑动窗口 / 分布式限流
- TransmittableThreadLocal 传递上下文（知道 ThreadLocal 会丢后，TTL 是答案之一，扩展阅读）
- 通知偏好设置（免打扰、按类型订阅）
- 大 V 读时聚合的完整实现（留桩）

## 13. 实施路线（推荐顺序，每步有独立验证点）

> 原则：先让前端"活"起来（读路径），再做写路径（异步生成），最后做增量（限流、广播）。每步做完都有明确的"成功长什么样"，不必等全部写完才联调。

### 第 1 步：建表
- 执行 §4.1 DDL（mysql01 容器内）；
- **验证**：`SHOW CREATE TABLE tb_notifications` 确认 `uk_notify`、`idx_user_status_time`、`comment_id NOT NULL` 三项就位。

### 第 2 步：脚手架代码
- 按 §4.1 写 `Notification` 实体（对照 Comments 风格，`@TableId(type = IdType.AUTO)`）；
- 按 §9 契约写 `NotificationVO`、`NotificationPageVO`、`NotificationReadDTO`、`NotifyEvent`；
- 写 `NotificationMapper` + XML 的批量 upsert（§4.3 第三条 SQL，foreach 拼多值）；
- `RedisConstants` 追加 §5.1 三个 key；
- **验证**：编译通过即可，本步无运行时行为。

### 第 3 步：读路径（Controller + Service 查询侧）
- 三个接口：`/notification/page`（§4.2，**先串行装配跑通，最后再改 supplyAsync 并行**）、`/notification/unread`（§5.2 读策略）、`/notification/read`（§4.3 批量 UPDATE + DEL 缓存）；
- **验证**：浏览器开 `http://192.168.64.4:8083/notifications.html`（不带 mock），页面显示"暂无消息"不报错；`/notification/unread` 返回全 0 且 Redis 里出现完整四 field Hash（空值防穿透生效）。**这一步做完前端就活了。**

### 第 4 步：通知落库核心（池线程业务逻辑）
- `NotificationService.sendEvent(NotifyEvent)`：解析收件人（查 answer 作者 / 笔记作者 / 评论作者，actor 自己跳过）→ 截断 content → `batchInsertWithUpsert` → 影响行数 ≥1 时 DEL 收件人未读缓存；任务整体 try-catch 打 error 日志；
- 临时写个测试 Controller 接口手工构造 NotifyEvent 调它；
- **验证**：手工调用后 DB 出现通知行、未读缓存 key 被删、重复调用不产生重复行（幂等）。

### 第 5 步：线程池 + AOP 接入（写路径自动化）
- §6.1 `notifyExecutor` Bean（参数理由写注释）；
- §7.2 `NotifyAspect`：`@Around` 前置快照点赞方向 → 成功才组装事件 → 提交池；`@Notify` 挂到 `addComments`、`likeComment`；
- **验证**：正常评论/点赞后消息页 1 秒内出现通知；做 §10 的 ThreadLocal 打印 null 实验和拒绝策略实验。

### 第 6 步：限流拦截器
- §8.2 `RateLimitInterceptor` + WebConfig 注册 order(2)；
- **验证**：临时 limit=3，连刷列表第 4 次弹「操作太频繁」；未登录访问通知接口走正常 401 不受限流影响。

### 第 7 步：关注广播（F6，多线程主战场，放最后）
- §6.3 `broadcastExecutor` + `fanoutAsync` 分片 + 批量 insert + pipeline DEL；`saveBlog` 挂 `@Notify(BLOG_PUBLISHED)`；
- 先单线程分片跑通，再换 CompletableFuture 并行 + whenComplete 汇总；CountDownLatch 对比练习（§6.3）；
- **验证**：§10 "F6 广播专项" 全组——重点做万粉耗时实验和池隔离反例实验。

### 第 8 步：全量验收
- 对照 §10 三组清单逐项打勾；§11 坑清单逐条自查；
- 完成后交 review。

> 卡住就停下来问，不要带着疑问往下堆；每步都可以单独提交。
