# PRD：系统可靠性与性能治理（B + C + D 整合版）

- 版本：V1.0
- 日期：2026-12-11
- 优先级定位：⭐⭐⭐（Outbox 租约补偿、MQ 手动 ACK 与死信兜底、批量查询消除 N+1、全链路 TraceId 透传、有界线程池治理）
- 分工：PRD 文档由 AI 整理；后端代码由本人按文档逐步实现
- 前置：模块 A（订单状态机 CAS + `cancelOrder` 自调用代理 + `afterCommit` 回补 Redis）已完成；**前端零改动，所有接口契约保持不变**

---

## 1. 背景与目标

项目已完成秒杀下单、延迟关单、Outbox 本地消息表、评论区、消息通知中心和 TraceId 雏形，但在并发边界、消息可靠性和查询性能上仍有 8 处典型生产隐患。本次治理不引入新中间件，专注把**已有架构打磨成经得起面试深挖的生产级代码**：

| 模块 | 编号 | 核心问题 | 治理目标 |
|---|---|---|---|
| **模块 B：消息可靠性** | B1 | Outbox 抢占成 `SENT` 后若服务宕机，消息永久卡死 | 基于 `nextTime` 实现**租约抢占**，超时可被其他实例/轮询接管 |
| | B2 | 秒杀 MQ 发送无 Confirm 失败回滚；消费端自动 ACK 易丢单 | 发送端 Confirm 校验失败回补 Redis；消费端手动 ACK + 死信队列 |
| **模块 C：通知与评论治理** | C1 | 通知列表查错用户 ID、短文 `substring` 越界、占用 `commonPool`、缺分页字段 | 改查 `sourceUserId`、防空截断、显式传线程池、使用 `NotificationPageVO` |
| | C2 | 一级评论通知 `commentId` 恒为 `0`，触发 `uk_notify` 误合并 | `addComments` 返回新评论 ID，AOP 在 `proceed` 后回填 `event` |
| | C3 | 评论列表存在严重 N+1 + 递归查库；删评论级联条件写反 | 改为 **3 次批量查询 + 内存组装**；修正一级/二级软删条件 |
| | C4 | 发笔记时关注流推箱被注释，`/blog/of/follow` 读不到新笔记 | 在 `fanoutAsync` 分片内顺带用 Redis Pipeline 写入粉丝 Feed 收件箱 |
| **模块 D：可观测性与线程池** | D1 | `TraceId` 仅停留在 HTTP 线程，进线程池和 MQ 后链路断裂 | 拦截器顺序提前 + 线程池 MDC 装饰器 + MQ Header 透传 |
| | D2 | `CacheClient`、`ShopServiceImpl` 存在 `Executors.newFixedThreadPool` 无界队列 | 统一收口到 `ThreadPoolConfig` 有界线程池，彻底消除 OOM 风险 |

---

## 2. 模块 B：本地消息表（Outbox）与秒杀 MQ 可靠性闭环

### B1. 修复 `OutboxSender` 在 `SENT` 状态宕机导致永久卡死

#### 问题定位
[OutboxSender.java](../src/main/java/com/zc/mybackdianping/config/OutboxSender.java)：
- `compensate()` 查出了 `status IN (PENDING, SENT, RETRY)` 且 `next_time <= now` 的记录；
- 但 `occupy()` 只更新 `status IN (PENDING, RETRY)`，一旦某实例把记录改为 `SENT` 后立刻崩溃，该记录将永远抢占失败、永久卡死。

#### 改造方案（租约抢占，无需改表结构）
复用现有 `msg_outbox.next_time` 字段作为**租约过期时间**：

1. 在 `OutboxSender` 中定义租约常量（例如 `private static final long LEASE_SECONDS = 30L;`）。
2. 修改 `occupy(MsgOutBox msg)`：
   - 抢占成功后，将 `status` 设为 `SENT`，同时把 `next_time` 推后 `LEASE_SECONDS` 秒；
   - `WHERE` 条件改为：**处于 `PENDING / RETRY`，或处于 `SENT` 但租约已过期（`next_time <= now`）**。

```java
private int occupy(MsgOutBox msg) {
    LocalDateTime now = LocalDateTime.now();
    return msgOutboxMapper.update(null, new LambdaUpdateWrapper<MsgOutBox>()
            .set(MsgOutBox::getStatus, SENT)
            .set(MsgOutBox::getNextTime, now.plusSeconds(LEASE_SECONDS))
            .eq(MsgOutBox::getId, msg.getId())
            .and(w -> w.in(MsgOutBox::getStatus, PENDING, RETRY)
                    .or(s -> s.eq(MsgOutBox::getStatus, SENT)
                            .le(MsgOutBox::getNextTime, now)))
    );
}
```

> **为什么有效？**
> - 正常投递耗时 < 3 秒，投递完立即变为 `CONFIRMED` 或 `RETRY`，30 秒租约期内不会被定时任务重复抢占；
> - 若进程在 `SENT` 期间崩溃，30 秒后 `compensate()` 扫描到该条记录且 `occupy()` 满足 `status = SENT AND next_time <= now`，自动接管重投（下游关单本身幂等，重复投递安全）。

---

### B2. 秒杀下单 MQ 发送失败回滚 + 消费端手动 ACK 与死信兜底

#### 问题定位
1. [Voucher3OrderServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/Voucher3OrderServiceImpl.java)：Lua 扣减 Redis 库存后直接 `convertAndSend`，未检查 Broker Confirm/Return，若发 MQ 失败或超时，Redis 库存被扣但订单永远不会落库（**库存泄漏/少卖**）。
2. [addOrderMq.java](../src/main/java/com/zc/mybackdianping/listener/addOrderMq.java)：使用默认自动 ACK 且无死信队列，消费时若 DB 抖动抛异常，消息可能无限重试或直接丢失。

#### 改造方案

##### 1. 声明秒杀队列 + 秒杀死信队列（[RabbitConfig.java](../src/main/java/com/zc/mybackdianping/config/RabbitConfig.java)）
新增常量：
```java
public static final String SECKILL_DLX_EXCHANGE = "seckill-dlx-exchange";
public static final String SECKILL_DLX_QUEUE    = "seckill-dlx-queue";
public static final String SECKILL_DLX_KEY      = "seckill.dlx";
```

用 `@Bean` 声明秒杀主队列与死信队列（注意：若 RabbitMQ 中已存在旧的无参 `seckill-queue`，启动前需先在管理后台删除旧队列再重启，否则会报 `PRECONDITION_FAILED`）：
```java
@Bean
public DirectExchange seckillExchange() {
    return new DirectExchange(SECKILL_EXCHANGE, true, false);
}

@Bean
public Queue seckillQueue() {
    return QueueBuilder.durable(SECKILL_QUEUE)
            .withArgument("x-dead-letter-exchange", SECKILL_DLX_EXCHANGE)
            .withArgument("x-dead-letter-routing-key", SECKILL_DLX_KEY)
            .build();
}

@Bean
public Binding seckillBinding() {
    return BindingBuilder.bind(seckillQueue()).to(seckillExchange()).with(SECKILL_ROUTING_KEY);
}

@Bean
public DirectExchange seckillDlxExchange() {
    return new DirectExchange(SECKILL_DLX_EXCHANGE, true, false);
}

@Bean
public Queue seckillDlxQueue() {
    return QueueBuilder.durable(SECKILL_DLX_QUEUE).build();
}

@Bean
public Binding seckillDlxBinding() {
    return BindingBuilder.bind(seckillDlxQueue()).to(seckillDlxExchange()).with(SECKILL_DLX_KEY);
}
```

##### 2. 秒杀发送端 Confirm 校验与失败回滚（[Voucher3OrderServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/Voucher3OrderServiceImpl.java)）
在 `seckillVoucher(Long voucherId)` 中，使用 `CorrelationData` 等待 Broker 确认（最多 3 秒），并检查 `ReturnedMessage`：
- 若 Confirm 失败、超时、被退回或抛异常 → **立即回滚 Redis**（`SREM seckill:order:{voucherId} userId`，若移除成功且库存 key 存在则 `INCR seckill:stock:{voucherId}`），并返回 `Result.fail("抢购人数过多，请稍后重试")`；
- 校验通过才返回 `Result.ok(orderId)`。

```java
CorrelationData cd = new CorrelationData(String.valueOf(orderId));
try {
    rabbitTemplate.convertAndSend(
            RabbitConfig.SECKILL_EXCHANGE,
            RabbitConfig.SECKILL_ROUTING_KEY,
            order,
            cd
    );
    CorrelationData.Confirm confirm = cd.getFuture().get(3, TimeUnit.SECONDS);
    if (confirm == null || !confirm.ack() || cd.getReturned() != null) {
        rollbackSeckillRedis(voucherId, userId);
        log.error("秒杀订单消息投递未确认，已回滚Redis库存，orderId={}", orderId);
        return Result.fail("下单失败，请重试");
    }
} catch (Exception e) {
    if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
    }
    rollbackSeckillRedis(voucherId, userId);
    log.error("秒杀订单消息发送异常，已回滚Redis库存，orderId={}", orderId, e);
    return Result.fail("下单失败，请重试");
}
```

##### 3. 秒杀消费端改为手动 ACK（[addOrderMq.java](../src/main/java/com/zc/mybackdianping/listener/addOrderMq.java)）
- 去掉 `@QueueBinding` 内联声明，改为 `queues = RabbitConfig.SECKILL_QUEUE, containerFactory = "orderListenerContainerFactory"`；
- 消费成功 → `channel.basicAck(deliveryTag, false)`；
- 捕获异常 → 记录日志并 `channel.basicNack(deliveryTag, false, false)`，让消息进入 `seckill-dlx-queue` 留档告警（避免无限 requeue 打死队列）；
- 注意：[Voucher3OrderServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/Voucher3OrderServiceImpl.java#L99) 中 `lock.tryLock()` 若拿不到锁，说明同用户并发消息正在处理，不应直接静默丢弃或误 ACK，建议改用 `lock.tryLock(5, TimeUnit.SECONDS)` 等待前一条释放，再由 `saveSeckillOrder` 内部查库做幂等判断。

---

## 3. 模块 C：消息通知中心与评论模块治理

### C1. 修复通知列表 4 处缺陷 + 接入自定义线程池

#### 问题定位
[NotificationServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/NotificationServiceImpl.java#L49-L119)：
1. `userIds` 收集了 `Notification::getUserId`（收件人自己），导致每条通知头像昵称全是自己；
2. `blog.getContent().substring(0, 20)` 在内容不足 20 字时抛 `StringIndexOutOfBoundsException`，且没有优先使用表里的内容快照 `n.getContent()`；
3. `CompletableFuture.supplyAsync(...)` 未传入自定义线程池，默认占用全局 `ForkJoinPool.commonPool()` 执行 DB IO；
4. 返回时新建了空 `Page<NotificationVO>`，未填 `total / current / size / pages`，也未用已建好的 `NotificationPageVO`，且漏填 `NotificationVO.sourceUserId`。

#### 改造方案
1. 注入 `notifyExecutor`（`@Qualifier("notifyExecutor") private final ExecutorService notifyExecutor;`；若 `NotificationServiceImpl` 用 `@RequiredArgsConstructor`，注意按字段名与 Bean 名一致或配合 `@Qualifier` 避免与 `broadcastExecutor` 冲突）。
2. 空列表时返回空的 `NotificationPageVO`（保持与非空返回结构一致，避免前端判断兼容问题）：
   ```java
   if (rows.isEmpty()) {
       return Result.ok(NotificationPageVO.builder()
               .records(List.of())
               .total(0).current(current).size(10).pages(0)
               .build());
   }
   ```
3. 列表查询排序增加 `.orderByDesc(Notification::getId)` 防止同秒分页抖动。
4. 收集 ID 改为 `Notification::getSourceUserId`，并对 `CompletableFuture.supplyAsync(..., notifyExecutor)` 显式指定线程池。
5. 装配 `NotificationVO` 时做空安全防御：
   - `User actor = userMap.get(n.getSourceUserId());` → 若 `actor == null`，昵称兜底 `"已注销用户"`，头像兜底 `""`；
   - `Blog blog = blogMap.get(n.getBlogId());` → 若 `blog == null`，标题兜底 `"笔记已删除"`；
   - `sourceUserId` 填入 `n.getSourceUserId()`；
   - `content` 直接取 `n.getContent()`（或 `StrUtil.maxLength(n.getContent(), 50)`），不再对 `blog.getContent()` 硬截 20 字符；
6. 用 [NotificationPageVO.java](../src/main/java/com/zc/mybackdianping/vo/NotificationPageVO.java) 返回完整分页字段（`records / total / current / size / pages`）。

---

### C2. 修复一级评论通知 `commentId` 恒为 `0` 导致防重误合并

#### 问题定位
- [NotifyAspect.java](../src/main/java/com/zc/mybackdianping/aop/NotifyAspect.java#L59-L65) 在 `pjp.proceed()` 之前设置 `event.setCommentId(Long.valueOf(comment.getAnswerId()))`。
- 当发布**一级评论**时，`answerId == 0`，导致落库时 `comment_id = 0`。同一用户对同一笔记发第 2 条一级评论时，会撞上唯一索引 `uk_notify(user_id, source_user_id, comment_id, type)` 而把前一条覆盖合并。
- 另外，`BLOG_PUBLISHED` 分支未检查 `Result.getSuccess()`，发布失败时仍会触发广播。

#### 改造方案
1. [CommentServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/CommentServiceImpl.java#L65)：`addComments` 成功时改为 `return Result.ok(comments.getId());`（把新生成的评论 ID 带出来）。
2. [NotifyAspect.java](../src/main/java/com/zc/mybackdianping/aop/NotifyAspect.java#L68-L81)：
   - 统一先判断 `if (!(result instanceof Result r) || !Boolean.TRUE.equals(r.getSuccess())) { return result; }`；
   - 若 `notify.scene() == NotifyScene.COMMENT_CREATED` 且 `event.getAnswerId() == 0`，从 `r.getData()` 取出新评论 ID 回填到 `event.setCommentId((Long) r.getData())`；
   - 若 `notify.scene() == NotifyScene.BLOG_PUBLISHED`，只在发布成功后投递到 `broadcastExecutor`（注意传 `blog.getTitle()` 作为内容快照，与通知 PRD §F6 对齐）。

---

### C3. 消除评论列表 N+1 与递归查库 + 修复删除级联条件

#### 问题定位
[CommentServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/CommentServiceImpl.java)：
1. **N+1 + 递归查询**（L209-L234）：`buildCommentVO` 对每条评论逐个查用户、查回复，并在回复里继续递归调 `buildCommentVO`，且未过滤 `status = 0`（会把已删除回复也查出来），一页评论会打几十上百条 SQL。
2. **删评论级联条件写反**（L172-L176）：
   ```java
   // 当前错误代码：一级评论查 answer_id（会漏掉“回复的回复”），二级评论反而查 parent_id（会把同楼所有回复删掉！），且加了 eq("user_id", userId) 导致删不掉别人的回复
   List<Comments> replies = query()
           .eq(isLevelOne ? "answer_id" : "parent_id" , comments.getId())
           .eq("status", SystemConstants.DEFAULT_STATUS_CODE)
           .eq("user_id", userId)
           .list();
   ```

#### 改造方案

##### 1. 评论分页与回复列表改为「3 次批量查询 + 内存组装」
对 `queryCommentPage`（一级评论分页）：
1. **SQL 1**：分页查询当前页一级评论（`blog_id = ? AND status = 0 AND parent_id = 0`），拿到 `rootList` 与 `rootIds`；若为空直接返回空 `CommentPageVO`。
2. **SQL 2**：一次性查出这些一级评论下的全部有效回复：
   ```java
   List<Comments> allReplies = query()
           .in("parent_id", rootIds)
           .eq("status", SystemConstants.DEFAULT_STATUS_CODE)
           .orderByAsc("create_time")
           .list();
   ```
   按 `parentId` 分组为 `Map<Integer, List<Comments>> replyGroupMap`，并建立 `Map<Long, Comments> allCommentMap`（用于 O(1) 查被回复评论 `answer` 的 `userId`）。
3. **SQL 3**：汇总 `rootList` + `allReplies` 中所有 `userId`（去重 Set），一次性 `userService.listByIds(userIds)` 转 `Map<Long, User>`。
4. **内存组装**：
   - 每条一级评论的 `replyCount = groupReplies.size()`；
   - `replies` 仅预展示**前 2 条**（与 `CommentVO` 注释 `// 前两条回复` 保持一致；如果前端想全展示则去掉 `.limit(2)`，但同样禁止递归）；
   - 对于“回复的回复”（`!reply.getParentId().equals(reply.getAnswerId())`），从 `allCommentMap` 和 `userMap` 取被回复者昵称，拼装到 `CommentVO.setContent(...)` 上，不再二次查库。

对 `getReplies(Integer parentId, Integer current)`（展开二级回复分页）：
- 同样改为 **批量查 `answerId` 对应的目标评论（若不在本页）+ 一次 `userService.listByIds` + 内存组装**，彻底删除递归方法 `buildCommentVO`。

##### 2. 修复 `deleteComment` 级联软删条件
- 删除**一级评论**（`isLevelOne == true`）：批量软删 `parent_id = comments.getId()` 且 `status = 0` 的全部子回复（**不要加 `eq("user_id", userId)`**，否则别人的回复会变成孤儿数据）；
- 删除**二级评论**（`isLevelOne == false`）：只软删直接回复它的子回复，即 `answer_id = comments.getId()` 且 `status = 0`（或仅软删自身，按你 `PRD-笔记评论.md` 约定即可，关键是绝不能按 `parent_id` 删）。
- 建议直接用单条批量 `UPDATE` 语句代替“先 `list()` 再 `updateBatchById()`”：
  ```java
  update().set("status", 1)
          .eq(isLevelOne ? "parent_id" : "answer_id", comments.getId())
          .eq("status", SystemConstants.DEFAULT_STATUS_CODE)
          .update();
  ```

---

### C4. 闭环关注流（Feed）写扩散

#### 问题定位
[BlogServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/BlogServiceImpl.java#L50-L58) 中原本写粉丝 Feed 收件箱的代码被注释掉了，导致 `getBlogsByFollow` 查不到博主新发笔记。

#### 改造方案
不要把推箱放回 `saveBlog` 主线程（会拖慢发笔记接口），直接在 [NotificationServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/NotificationServiceImpl.java#L264-L288) 的 `fanoutAsync` 分片任务中顺带完成：
1. 在 `fanoutAsync` 开始前记录统一时间戳 `long now = System.currentTimeMillis();`；
2. 每个 200 人分片在 `batchInsertWithUpsert(rows)` 之后，调用一次 Redis Pipeline 同时完成两件事（仅 1 次网络 RTT）：
   - 删除该分片粉丝的未读数缓存 `DEL notify:uncount:{fanId}`；
   - 将新笔记写入粉丝 Feed 收件箱 `ZADD blog:fans:{fanId} now blogId`（对应常量 `RedisConstants.BLOG_FANS_KEY`）。

```java
private void syncRedisAfterFanout(List<Long> idsSlice, Long blogId, long score) {
    byte[] blogIdBytes = blogId.toString().getBytes(StandardCharsets.UTF_8);
    stringRedisTemplate.executePipelined((RedisCallback<Object>) connection -> {
        for (Long fanId : idsSlice) {
            connection.keyCommands().del((RedisConstants.NOTIFY_UNCOUNT_KEY + fanId).getBytes(StandardCharsets.UTF_8));
            connection.zSetCommands().zAdd(
                    (RedisConstants.BLOG_FANS_KEY + fanId).getBytes(StandardCharsets.UTF_8),
                    score,
                    blogIdBytes
            );
        }
        return null;
    });
}
```

---

## 4. 模块 D：全链路 TraceId 透传与线程池治理

### D1. 实现 HTTP → 线程池 → RabbitMQ 全链路 TraceId 透传

#### 问题定位
1. [WebConfig.java](../src/main/java/com/zc/mybackdianping/config/WebConfig.java#L31-L36) 中 `TraceIdInterceptor` 与 `RedisInterceptor` 同为 `order(0)` 且注册在后，导致认证拦截器阶段日志没有 `traceId`。
2. [application.yml](../src/main/resources/application.yml) 未配置日志格式输出 `%X{traceId}`。
3. 异步线程池（`notifyExecutor`、`broadcastExecutor`、`insertHistoryExecutor`、`@Async`、`CompletableFuture`）和 RabbitMQ 消费者运行在独立线程，无法继承父线程 `ThreadLocal(MDC)`。

#### 改造方案

##### 1. 拦截器提前 + 日志输出配置
- [WebConfig.java](../src/main/java/com/zc/mybackdianping/config/WebConfig.java)：将 `TraceIdInterceptor` 的顺序改为 `.order(-1)`。
- [application.yml](../src/main/resources/application.yml) 增加日志 pattern：
  ```yaml
  logging:
    pattern:
      console: "%d{yyyy-MM-dd HH:mm:ss.SSS} [%thread] [%X{traceId:-NO_TRACE}] %-5level %logger{36} - %msg%n"
  ```

##### 2. 线程池 MDC 透传（[ThreadPoolConfig.java](../src/main/java/com/zc/mybackdianping/config/ThreadPoolConfig.java)）
将自定义 `ThreadPoolExecutor` 封装为一个支持 MDC 透传的轻量子类 `MdcThreadPoolExecutor`（重写 `execute(Runnable)`），或者换用 Spring `ThreadPoolTaskExecutor` + `TaskDecorator`：

```java
// 方式一（变动最小，直接兼容你现有注入的 ThreadPoolExecutor 类型）：
public class MdcThreadPoolExecutor extends ThreadPoolExecutor {
    public MdcThreadPoolExecutor(int corePoolSize, int maximumPoolSize, long keepAliveTime,
                                 TimeUnit unit, BlockingQueue<Runnable> workQueue,
                                 ThreadFactory threadFactory, RejectedExecutionHandler handler) {
        super(corePoolSize, maximumPoolSize, keepAliveTime, unit, workQueue, threadFactory, handler);
    }

    @Override
    public void execute(Runnable command) {
        Map<String, String> contextMap = MDC.getCopyOfContextMap();
        super.execute(() -> {
            Map<String, String> previous = MDC.getCopyOfContextMap();
            try {
                if (contextMap != null) {
                    MDC.setContextMap(contextMap);
                } else {
                    MDC.clear();
                }
                command.run();
            } finally {
                // 还原/清理，防止线程复用导致 traceId 串味
                if (previous != null) {
                    MDC.setContextMap(previous);
                } else {
                    MDC.clear();
                }
            }
        });
    }
}
```
> **注意**：`notifyExecutor`、`broadcastExecutor`、`insertHistoryExecutor` 以及新增的 `cacheRebuildExecutor` 全部使用 `MdcThreadPoolExecutor` 创建；同时用 `AtomicInteger` 替代 `System.nanoTime()` 做线程编号（如 `notify-1`, `notify-2`），日志更清晰。

##### 3. RabbitMQ 生产/消费端透传（[RabbitConfig.java](../src/main/java/com/zc/mybackdianping/config/RabbitConfig.java)）
- **生产端**：在 `RabbitTemplate` 上添加 `BeforePublishPostProcessors`（可通过 `RabbitTemplateCustomizer` 或初始化回调设置），发送消息前把当前 `MDC.get("traceId")` 写入消息 Header（`message.getMessageProperties().setHeader("traceId", traceId)`）。
- **消费端**：在 `orderListenerContainerFactory`（以及默认监听工厂）上通过 `factory.setAdviceChain(...)` 挂载一个 `MethodInterceptor`，消费前从 `Message` 的 Header 中取出 `traceId`（若没有则新建一个 UUID）写入 `MDC`，`finally` 中 `MDC.remove("traceId")`。
- **定时任务兜底（可选加分）**：在 `OutboxSender.compensate()` 和 `OrderTimeoutReconcileJob` 单条处理循环内，若当前无 `traceId`，生成一个 `job-{uuid}` 放入 MDC，处理完清理，方便排查定时补偿日志。

---

### D2. 收口硬编码的无界线程池，消除 OOM 隐患

#### 问题定位
- [CacheClient.java](../src/main/java/com/zc/mybackdianping/utils/CacheClient.java#L26)：`Executors.newFixedThreadPool(10)`（底层是无界 `LinkedBlockingQueue`，高并发缓存重建可能引发 OOM，且无法享受 MDC 透传与优雅停机）。
- [ShopServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/ShopServiceImpl.java#L41)：同样有一份 `Executors.newFixedThreadPool(10)` 及已被 `CacheClient` 替代的私有方法（L116-L263）。

#### 改造方案
1. 在 [ThreadPoolConfig.java](../src/main/java/com/zc/mybackdianping/config/ThreadPoolConfig.java) 新增有界线程池 Bean：
   ```java
   @Bean(destroyMethod = "shutdown")
   public ThreadPoolExecutor cacheRebuildExecutor() {
       AtomicInteger idx = new AtomicInteger(1);
       return new MdcThreadPoolExecutor(
               4, 8, 60, TimeUnit.SECONDS,
               new ArrayBlockingQueue<>(128),
               r -> new Thread(r, "cache-rebuild-" + idx.getAndIncrement()),
               new ThreadPoolExecutor.DiscardPolicy() // 缓存重建队列满时直接丢弃，由下次请求再触发，不拖垮主线程
       );
   }
   ```
2. 在 [CacheClient.java](../src/main/java/com/zc/mybackdianping/utils/CacheClient.java) 中删除静态 `CACHE_REBUILD_EXECUTOR`，改为构造注入 `@Qualifier("cacheRebuildExecutor") private final ExecutorService cacheRebuildExecutor;`。
3. 清理 [ShopServiceImpl.java](../src/main/java/com/zc/mybackdianping/service/Impl/ShopServiceImpl.java) 中未再使用的 `CACHE_REBUILD_EXECUTOR` 以及已迁移到 `CacheClient` 的死代码。

---

## 5. 实施踩坑提醒

1. **RabbitMQ 队列参数变更坑**：给 `seckill-queue` 增加 `x-dead-letter-exchange` 后，如果 RabbitMQ 里已经有旧的同名队列，启动会报错 `INEQUIVALENT_ARG`。**先去 RabbitMQ 控制台（15672 端口）把旧 `seckill-queue` 删掉再启动应用**。
2. **Bean 注入歧义坑**：`ThreadPoolConfig` 里有 4 个 `ThreadPoolExecutor` 类型的 Bean，用 `@RequiredArgsConstructor` 构造注入时，Lombok 默认**不会**把 `@Qualifier` 复制到构造方法参数上！解决办法：
   - 要么写显式构造方法，在参数上加 `@Qualifier("notifyExecutor")`；
   - 要么在项目根目录建 `lombok.config` 写入 `lombok.copyableAnnotations += org.springframework.beans.factory.annotation.Qualifier`。
3. **Outbox 消费者幂等性**：B1 的租约重投机制要求下游消费者必须幂等；你现有的 `cancelOrder(id, true)` 已经通过 `WHERE id=? AND status=1` 保证了幂等，可直接复用。
4. **`CallerRunsPolicy` 与 MDC 还原**：`notifyExecutor` 使用了 `CallerRunsPolicy`，队列满时会退化到调用方 HTTP 线程直接执行。所以 `MdcThreadPoolExecutor` 的 `finally` 必须恢复 `previous`（而不是无脑 `MDC.clear()`），否则会把 HTTP 主线程后续的 `traceId` 给清空！

---

## 6. 建议实施顺序与验收清单

建议按 **D2 → D1 → B1 → B2 → C1 → C2 → C3 → C4** 的顺序动手（先把线程池和 TraceId 铺好，后面调 B/C 时看日志会非常爽）：

- [ ] **D2 验收**：全局搜索 `Executors.new` 结果为 0；服务关闭时控制台无未销毁线程告警。
- [ ] **D1 验收**：调用一次秒杀下单接口，复制响应头里的 `traceId` 在控制台搜索，能串联看到 `Controller → Voucher3OrderService → addOrderMq 消费线程 → OutboxSender → orderTimeoutMq 消费线程`。
- [ ] **B1 验收**：手动将 `msg_outbox` 一条记录改为 `status = 1` 且 `next_time` 设为 1 分钟前，等待补偿任务触发后，该记录被重新抢占并成功变为 `status = 2`。
- [ ] **B2 验收**：
  - 临时停掉 RabbitMQ 发起秒杀，接口返回失败且 Redis 库存与已购 Set 均已回滚；
  - 恢复 RabbitMQ，在 `handleSeckillOrder` 人为抛一次异常，确认消息进入 `seckill-dlx-queue` 而非丢失或死循环刷屏。
- [ ] **C1 验收**：A 用户评论 B 用户的 5 字短笔记，B 查 `/notification/list`：头像昵称为 A、无越界异常、返回完整 `total/pages`、日志显示执行线程名为 `notify-x`（不再是 `ForkJoinPool.commonPool-worker`）。
- [ ] **C2 验收**：A 用户对 B 用户的同一笔记连续发 2 条一级评论，`tb_notifications` 生成 2 条 `comment_id` 不同的记录。
- [ ] **C3 验收**：
  - 查看包含多条回复的一页评论，控制台 SQL 数稳定在 **3 条以内**；
  - 删除含他人回复的一级评论后，该楼层下所有子回复均被软删（`status = 1`）。
- [ ] **C4 验收**：博主发布新笔记后，粉丝调用 `/blog/of/follow` 能立刻刷到该笔记，且 Redis `blog:fans:{fanId}` 已写入对应 `blogId`。

---

## 7. 完成后可写入简历的亮点话术

完成本 PRD 后，你简历上的项目描述可以直接升级为：

- **高可靠异步下单与延迟关单体系**：基于 Redis Lua 预扣减 + RabbitMQ 异步削峰实现秒杀下单，发送端引入 Publisher Confirm/Return 失败回补机制，消费端采用手动 ACK + 死信队列兜底；订单超时取消引入 **本地消息表（Outbox）+ 租约抢占补偿 + 定时对账** 三重保障，解决消息丢失与节点宕机 `SENT` 态卡死问题。
- **高并发互动与查询性能优化**：基于自定义 `@Notify` AOP 与多线程池隔离解耦站内通知，结合 200 人分片并发写库与 Redis Pipeline 同步更新粉丝 Feed 流与未读缓存；重构多级评论查询为「批量 IN + 内存组装」，消除 N+1 与递归查库问题，单页 SQL 数从数十条降至 3 条以内。
- **全链路可观测性与线程池治理**：设计基于 MDC 的全链路 `TraceId` 透传机制，打通 HTTP 拦截器、自定义有界线程池及 RabbitMQ 生产/消费链路，并统一收口无界线程池消除 OOM 风险。
