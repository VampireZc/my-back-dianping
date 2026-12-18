# PRD：我的订单 V2 —— 超时未支付自动取消

- 版本：V2.0
- 日期：2026-11-26
- 优先级定位：⭐⭐⭐（RabbitMQ 延迟消息 + 死信队列、幂等消费、DB/Redis 双写一致性、兜底补偿）
- 分工：需求文档 + 前端倒计时由 AI 完成；后端由本人实现
- 前置：V1 订单功能（`docs/PRD-我的订单.md`）已上线；Docker 内 RabbitMQ 可用

---

## 1. 背景与目标

V1 的订单只有"用户主动取消"，未支付订单会永远挂在 `status=1`，占着库存（秒杀券还占着 Redis 库存）。V2 目标：

1. 下单后 **15 分钟未支付自动取消**，状态置 4；
2. 取消时**回补库存**：普通券回补 DB，秒杀券回补 DB + Redis；
3. 与支付动作**并发安全**：15 分钟整点支付和自动取消同时发生，只能有一个生效；
4. **消息不丢**：MQ 宕机、消费者宕机、发送失败都不能导致订单漏取消。

## 2. 方案选型（结论与理由）

| 候选 | 结论 | 理由 |
|---|---|---|
| JDK DelayQueue / 内存 @Scheduled | ❌ | 重启丢全部定时任务 |
| Redis key 过期通知 | ❌ | 通知发后即忘，消费者离线即丢；惰性过期时间不准 |
| Redis ZSet 时间轮 | 备选 | 可行，但定时器绑死 Redis，需自写轮询 |
| **RabbitMQ TTL + 死信队列** | ✅ 主链路 | 消息持久化、重启不丢、天然"固定时长后投递一次"，且项目已有 MQ |
| **DB 定时扫描** | ✅ 兜底 | 每分钟扫 `status=1 AND create_time < now-15min`，兜住一切消息链路故障 |

主链路保证**准时**，兜底保证**不漏**。两者共用同一个取消方法，靠幂等条件互不冲突。

## 3. MQ 拓扑设计

### 3.1 常量（追加到 `RabbitConfig`，沿用现有命名风格）

```java
public static final String ORDER_DELAY_EXCHANGE  = "order-delay-exchange";
public static final String ORDER_DELAY_QUEUE     = "order-delay-queue";
public static final String ORDER_DELAY_KEY       = "order.delay";
public static final String ORDER_DLX_EXCHANGE    = "order-dlx-exchange";
public static final String ORDER_CANCEL_QUEUE    = "order-cancel-queue";
public static final String ORDER_CANCEL_KEY      = "order.cancel";
```

### 3.2 队列声明（用 @Bean，因为要带 arguments；秒杀那条内联 @QueueBinding 写法带不了 TTL 参数）

```java
@Bean
public Queue orderDelayQueue() {
    return QueueBuilder.durable(ORDER_DELAY_QUEUE)
            .withArgument("x-message-ttl", orderTimeoutMs)          // 从配置读，见 3.4
            .withArgument("x-dead-letter-exchange", ORDER_DLX_EXCHANGE)
            .withArgument("x-dead-letter-routing-key", ORDER_CANCEL_KEY)
            .build();
}

@Bean
public DirectExchange orderDelayExchange() { return new DirectExchange(ORDER_DELAY_EXCHANGE, true, false); }

@Bean
public Binding orderDelayBinding() { return BindingBuilder.bind(orderDelayQueue()).to(orderDelayExchange()).with(ORDER_DELAY_KEY); }

@Bean
public DirectExchange orderDlxExchange() { return new DirectExchange(ORDER_DLX_EXCHANGE, true, false); }

@Bean
public Queue orderCancelQueue() { return QueueBuilder.durable(ORDER_CANCEL_QUEUE).build(); }

@Bean
public Binding orderCancelBinding() { return BindingBuilder.bind(orderCancelQueue()).to(orderDlxExchange()).with(ORDER_CANCEL_KEY); }
```

流转图：

```
下单成功 ─convertAndSend─> order-delay-exchange ─order.delay─> order-delay-queue
                                                                    │ 消息存活满 TTL 过期
                                                                    ▼ 成为死信，按 x-dead-letter-* 路由
                              order-cancel-queue <─order.cancel─ order-dlx-exchange
                                    │
                                    ▼
                            OrderTimeoutListener（手动 ack）
```

### 3.3 消息体

新建 `dto/OrderTimeoutMessage`：`orderId`、`voucherId`、`userId`、`seckill`（boolean，标记是否秒杀单，决定要不要回补 Redis 库存）。Jackson 转换器已全局配置，直接发对象。

### 3.4 超时时长可配置

`application.yml` 加：

```yaml
order:
  timeout:
    minutes: 15
```

代码里 `@Value("${order.timeout.minutes:15}")` 换算成毫秒注入。**联调时把它改成 0.2（12 秒）跑验收**，别真等 15 分钟。

### 3.5 发送点（两处，都是"订单落库成功之后"）

1. **普通券**：`VoucherOrderServiceImpl.createVoucherOrder`，`save(order)` 成功、return ok 之前发；
2. **秒杀券**：`Voucher3OrderServiceImpl` 的消费者 `createOrder` 里 `save(order)` 之后发（秒杀的订单行是在消费者里创建的，发送点必须跟着走）。

纪律：
- **放在落库之后**：先有订单再发定时消息，反了会出现"订单回滚了消息还在跑"；
- **发送失败不能让下单失败**：try-catch 记 error 日志即可，兜底扫描会补；
- 不要放进数据库事务里发（本地事务管不到 MQ，回滚不了已发消息）。

## 4. 消费者与取消核心

### 4.1 手动 ack 容器工厂

```java
@Bean
public SimpleRabbitListenerContainerFactory orderListenerFactory(ConnectionFactory cf) {
    SimpleRabbitListenerContainerFactory f = new SimpleRabbitListenerContainerFactory();
    f.setConnectionFactory(cf);
    f.setAcknowledgeMode(AcknowledgeMode.MANUAL);
    f.setMessageConverter(jacksonMessageConverter());   // 复用现有 Bean
    return f;
}
```

### 4.2 监听器

```java
@RabbitListener(queues = RabbitConfig.ORDER_CANCEL_QUEUE,
                containerFactory = "orderListenerFactory")
public void onOrderTimeout(OrderTimeoutMessage msg, Channel channel,
                           @Header(AmqpHeaders.DELIVERY_TAG) long tag) throws IOException {
    try {
        orderTimeoutService.handleTimeout(msg);     // 内部幂等，重复消费安全
        channel.basicAck(tag, false);
    } catch (Exception e) {
        log.error("超时取消处理失败 orderId={}", msg.getOrderId(), e);
        channel.basicNack(tag, false, true);        // 重投，靠幂等条件保证不重复回补
    }
}
```

### 4.3 取消核心方法（**全方案的心脏**，兜底任务复用同一个方法）

```java
@Transactional
public VoucherOrder cancelIfUnpaid(Long orderId) {
    // ① 幂等 + 并发防线：只取消 status=1 的订单
    boolean ok = voucherOrderService.update()
            .set("status", 4)
            .set("cancel_time", LocalDateTime.now())
            .eq("id", orderId)
            .eq("status", 1)
            .update();
    if (!ok) return null;              // 已支付 / 已取消 / 重复消息 → 到此为止

    // ② 同一事务回补 DB 库存
    VoucherOrder order = voucherOrderService.getById(orderId);
    seckillVoucherService.update()
            .setSql("stock = stock + 1")
            .eq("voucher_id", order.getVoucherId())
            .update();
    return order;                      // 返回非 null 表示"本次真的取消了"
}
```

调用方（监听器 / 兜底任务）拿到非 null 才做 Redis 动作：

```java
VoucherOrder order = cancelIfUnpaid(msg.getOrderId());
if (order == null) return;                       // 重试时这里返回 null，不会二次 INCR
if (msg.isSeckill()) {
    retryIncr(RedisConstants.SECKILL_STOCK_KEY + order.getVoucherId());   // 重试3次+error日志
}
orderService.updateVersion(order.getUserId());   // 复用 V1 版本号，失效订单列表缓存
```

**为什么 `AND status = 1` 能同时解决三个问题**：

| 场景 | 表现 |
|---|---|
| 消息重复消费 / nack 重投 | 第二次影响行数 0，直接返回，不二次回补 |
| 15 分钟整点用户支付成功 | 支付 `1→2` 与取消 `1→4` 在行锁上排队，只有一个拿到 `status=1`，另一个影响行数 0 退出。**无需分布式锁** |
| 用户已手动取消 | 状态已是 4，取消 no-op |

## 5. 兜底补偿任务

```java
@Scheduled(cron = "0 * * * * ?")     // 每分钟；配置类加 @EnableScheduling
public void compensateTimeoutOrders() {
    List<VoucherOrder> list = voucherOrderService.list(
            new QueryWrapper<VoucherOrder>()
                    .eq("status", 1)
                    .lt("create_time", LocalDateTime.now().minusMinutes(timeoutMinutes)));
    for (VoucherOrder o : list) {
        VoucherOrder cancelled = cancelIfUnpaid(o.getId());
        if (cancelled != null && isSeckill(o.getVoucherId())) {
            retryIncr(RedisConstants.SECKILL_STOCK_KEY + o.getVoucherId());
        }
        if (cancelled != null) orderService.updateVersion(o.getUserId());
    }
}
```

覆盖三类故障：发送时 MQ 不可用、消费者宕机窗口、消息意外丢失。与主链路并发执行也安全（同一个幂等条件）。

## 6. Redis 一致性规则汇总

| Key | 取消时动作 | 时机 | 失败处理 |
|---|---|---|---|
| `seckill:stock:{voucherId}` | `INCR 1`（仅秒杀单） | DB 事务提交**之后** | 重试 3 次 + error 日志；对账任务可选 |
| `order:ver:{userId}` | `INCR`（复用 `updateVersion`） | 同上 | 同上；丢了最坏是列表缓存多活 30min |
| `order:page:{uid}:{ver}:{status}` | 不碰 | — | 版本号一变自然 miss |

纪律三条：

1. **DB 是唯一权威**，Redis 库存只是秒杀热路径的镜像；一切"先改 DB，提交后再改 Redis"；
2. **回补用单命令原子操作**（`INCR` / `setSql("stock = stock + 1")`），禁止 GET-改-SET；
3. **崩溃窗口**（DB 已取消、INCR 未执行）靠"重试 + 兜底任务走同一段代码"收敛；学有余力加一个低峰对账：`Redis stock 与 DB stock 不一致时以 DB 为准重写`（选做，验收不强制）。

## 7. 前端增量（AI 实现）

`order.html` 的 `status=1` 卡片加支付倒计时：

- 展示 `剩余 mm:ss`（`createTime + timeoutMinutes` 本地计算，超时时长前端硬编码 15 与 PRD 一致）；
- 归零自动 `queryOrders()` 刷新（此时后端已取消或兜底即将取消）；
- 倒计时期间用户仍可用"取消订单/去支付"按钮，行为不变。

mock 模式：倒计时基于 mock 的 createTime 正常跑。

## 8. 验收清单

- [ ] 队列声明成功：RabbitMQ 管理台可见 `order-delay-queue`（带 TTL+DLX 参数）与 `order-cancel-queue`，均 durable
- [ ] 普通券下单不支付，TTL 调成 12 秒后约 12~13 秒内 status 变 4，`tb_seckill_voucher.stock` +1
- [ ] 秒杀券同上，且 Redis `seckill:stock:{id}` +1（`GET` 对比）
- [ ] 取消后订单页（V1 缓存）刷新能看到"已取消"，验证 `updateVersion` 生效
- [ ] 超时前支付：订单 status=2，之后不再被取消（观察 2 分钟）
- [ ] 并发竞态：把 TTL 调 5 秒，第 5 秒手动点支付，多次重复，结果只可能是"已支付"或"已取消"之一，库存只回补一次或零次
- [ ] 重复消费：管理台对 `order-cancel-queue` 手动 requeue 一条已处理消息，库存不变
- [ ] 消费者宕机：停后端服务 → 下单 → 过超时时间 → 启动后端，消息仍被消费并取消（持久化验证）
- [ ] MQ 宕机：停 rabbitmq 容器 → 下单（下单应成功，发送失败只记日志）→ 过超时时间 → 兜底任务在 1 分钟内取消并回补
- [ ] 兜底与主链路不重复：正常流程下观察日志，同一订单取消只执行一次（`cancelIfUnpaid` 返回 true 仅一次）
- [ ] 前端：status=1 卡片显示倒计时，归零自动刷新为已取消；mock 模式同样可演示

## 9. 坑清单（实现时对照）

1. TTL 用**队列级**（统一 15 分钟）。消息级 TTL 有队头阻塞：队列只检查队头是否过期。将来要做"每单不同超时"再上 delayed 插件或时间轮。
2. `x-message-ttl` 参数类型是 long，`withArgument` 别传字符串。
3. 队列参数**创建后不可改**：改 TTL 必须先删队列（管理台或 `rabbitmqctl delete_queue`），否则启动报 PRECONDITION_FAILED。联调改 TTL 时记得删旧队列。
4. 手动 ack 别忘了 `containerFactory` 指向自定义工厂，否则默认自动 ack，异常时消息直接丢。
5. nack 重投 + 幂等条件组合使用；不要 nack(requeue=false) 后不记日志（消息静默消失）。
6. 秒杀发送点在**消费者 createOrder 里**，不是下单接口里——V3 的订单行是消费者落的库。
7. `@Scheduled` 需要任一配置类加 `@EnableScheduling`。
8. 回补库存不要加 `gt("stock", 0)` 这类条件（回补不需要乐观锁，取消多少补多少）；但**也不要**加 `lt(stock, total)` 之外的想象条件，保持 `stock = stock + 1`。
9. 消息体带 `seckill` 标记，别在取消时反查"这单是不是秒杀"（多一次查询还引入歧义）。

## 10. 非目标（V2 不做）

- 支付网关真实回调（仍是模拟支付）
- 部分退款 / 已支付订单的超时处理
- 每单可变超时时长（需 delayed 插件或时间轮）
- Redis 库存对账任务（选做练习，不验收）
- 取消原因细分 / 用户通知（可复用通知中心 V1 的 type 扩展，留作联动练习）

---

## 附录 A：备选方案 —— rabbitmq_delayed_message_exchange 插件

> 本附录是 §3 拓扑 + §3.5 发送点的**替换实现**，§4 消费者、§4.3 取消核心、§5 兜底、§6 Redis 规则、§8 验收**全部不变**。想换方案时只改附录涉及的两处代码。

### A.1 原理与适用场景

插件提供一种自定义交换机类型 `x-delayed-message`：消息发布时带 `x-delay` 头，交换机自己把消息扣留到点再路由，**不需要 TTL 队列和死信交换机**。

- 延迟时长是**每条消息的头**，天然支持"每单不同超时"（VIP 30 分钟、秒杀单 5 分钟），没有 TTL 方案的队头阻塞问题；
- 拓扑从"2 交换机 + 2 队列"简化为"1 交换机 + 1 队列"；
- 代价：插件是社区维护的 Erlang 模块，**官方镜像不带**，要自己装且版本必须和 broker 对齐；延迟消息存在 broker 内部的 Mnesia 表里，海量延迟消息会吃内存。

选型口诀：**超时时长统一且不想运维插件 → 主方案 TTL+DLX；超时可变或想要最简拓扑 → 插件方案**。

### A.2 Docker 环境安装插件

先查 broker 版本：`docker exec <rabbit容器> rabbitmqctl status | grep "RabbitMQ version"`，去插件 GitHub releases 下载**对应大版本**的 `.ez`（3.13 的插件装到 4.x broker 上会启用失败）。

路线一（推荐，一劳永逸）：虚拟机上自建镜像

```dockerfile
# Dockerfile.rabbitmq
FROM rabbitmq:3.13-management
COPY rabbitmq_delayed_message_exchange-3.13.0.ez /opt/rabbitmq/plugins/
RUN rabbitmq-plugins enable rabbitmq_delayed_message_exchange
```

```bash
docker build -f Dockerfile.rabbitmq -t rabbitmq-delayed:3.13 .
# compose 里把 image 换成 rabbitmq-delayed:3.13，其余 volumes/ports 不动
```

路线二（学习期快速验证）：直接塞进运行中的容器

```bash
docker cp rabbitmq_delayed_message_exchange-3.13.0.ez <rabbit容器>:/opt/rabbitmq/plugins/
docker exec <rabbit容器> rabbitmq-plugins enable rabbitmq_delayed_message_exchange
```

注意：容器重建后路线二的插件会丢（镜像层没变），所以验收完要么固化成路线一，要么接受每次重建容器重装。**不要用 compose 把宿主机目录挂载到 /opt/rabbitmq/plugins**——会遮掉镜像自带的全部内置插件，broker 直接起不来。

验证：`rabbitmq-plugins list | grep delayed` 显示 `[E*]`，或管理台新建交换机时类型下拉里出现 `x-delayed-message`。

### A.3 拓扑与声明代码（替换 §3.2 的四个 Bean）

```java
public static final String ORDER_DELAY_EXCHANGE = "order-delay-exchange";  // 类型变了，名字可沿用
public static final String ORDER_CANCEL_QUEUE   = "order-cancel-queue";
public static final String ORDER_CANCEL_KEY     = "order.cancel";

@Bean
public CustomExchange orderDelayExchange() {
    Map<String, Object> args = new HashMap<>();
    args.put("x-delayed-type", "direct");      // 扣留结束后内部按 direct 路由
    return new CustomExchange(ORDER_DELAY_EXCHANGE, "x-delayed-message", true, false, args);
}

@Bean
public Queue orderCancelQueue() { return QueueBuilder.durable(ORDER_CANCEL_QUEUE).build(); }

@Bean
public Binding orderCancelBinding() {
    return BindingBuilder.bind(orderCancelQueue()).to(orderDelayExchange()).with(ORDER_CANCEL_KEY).noargs();
}
```

没有 delay 队列、没有 DLX：消息直接进 `order-delay-exchange`，被扣留 15 分钟后投递给 `order-cancel-queue`。

```
下单成功 ─convertAndSend(带 x-delay 头)─> order-delay-exchange (x-delayed-message)
                                              │ 扣留 15 分钟
                                              ▼
                                        order-cancel-queue ──> OrderTimeoutListener（同 §4）
```

### A.4 发送代码（替换 §3.5 的 convertAndSend 调用）

```java
private void sendTimeoutMessage(VoucherOrder order, boolean seckill) {
    OrderTimeoutMessage msg = new OrderTimeoutMessage(
            order.getId(), order.getVoucherId(), order.getUserId(), seckill);
    rabbitTemplate.convertAndSend(
            RabbitConfig.ORDER_DELAY_EXCHANGE,
            RabbitConfig.ORDER_CANCEL_KEY,
            msg,
            m -> {   // MessagePostProcessor：给消息加延迟头
                m.getMessageProperties().setDelay(timeoutMinutes * 60 * 1000);
                return m;
            });
}
```

`setDelay` 就是写 `x-delay` 头的语法糖。因为延迟在消息头上，**每单不同超时只需传不同参数**，这是相对主方案的最大收益。发送时机纪律不变：落库之后、try-catch 不让下单失败。

### A.5 不变的部分

消费者、手动 ack 工厂、`cancelIfUnpaid`、兜底扫描、Redis 三条纪律、幂等条件——**一字不改**。插件只替换"定时器"，不替换"取消逻辑"，这正是 §4.3 把取消抽成独立方法的价值。

### A.6 与主方案对照表

| 维度 | TTL + DLX（主方案） | delayed 插件（本附录） |
|---|---|---|
| 额外依赖 | 无 | 插件 .ez，版本需对齐 broker |
| 拓扑 | 2 交换机 + 2 队列 | 1 交换机 + 1 队列 |
| 延迟粒度 | 队列级统一（消息级有队头阻塞） | 每消息独立 |
| 延迟消息存储 | 队列本身（持久化队列） | broker 内 Mnesia 表（持久化，重启不丢） |
| 重启存活 | ✅ | ✅（插件的延迟存储落盘） |
| 运维风险 | 改 TTL 要删队列 | 升级 RabbitMQ 要换插件包；容器重建丢插件（路线二） |
| 海量延迟单 | 队列堆积，常规 | Mnesia 内存压力，需关注 |

### A.7 插件方案专属坑

1. 交换机类型必须声明为 `x-delayed-message` 且带 `x-delayed-type` 参数；插件未启用时启动直接报 `unknown exchange type 'x-delayed-message'`——看到这个错先查插件，别查代码。
2. 交换机参数同样**创建后不可变**：先用了 direct 类型声明同名交换机，再换插件方案会 PRECONDITION_FAILED，换方案前先删旧交换机。
3. `x-delay` 漏设 = 消息立即投递：消费者会立刻跑一次 `cancelIfUnpaid`（返回 null，无副作用），但订单就**永远不会被自动取消**了，只剩兜底扫描兜着。联调时故意漏一次头，观察日志验证这个退化行为，印象会很深。
4. 插件版本与 broker 大版本强绑定；`rabbitmq-plugins enable` 后无需重启 broker，但**已声明的旧类型交换机不会自动迁移**。
5. 管理台看延迟中的消息：delay 队列里没有、cancel 队列里也没有，它们在交换机的扣留存储里——别以为消息丢了。

### A.8 验收增量（在 §8 基础上追加）

- [ ] `rabbitmq-plugins list` 中 delayed 插件为启用态；管理台交换机详情 Type 显示 `x-delayed-message`
- [ ] 下单后管理台两个队列均无消息堆积（扣留中），到点 cancel 队列出现 1 条并被消费
- [ ] 延迟中途重启 rabbitmq 容器，到点消息仍投递（持久化验证）
- [ ] 同一队列混发 5 秒 / 60 秒两种 `x-delay` 的消息，各自准时投递、互不阻塞（队头阻塞对照实验）
- [ ] 故意不发 `x-delay` 头：消息立即投递，`cancelIfUnpaid` 返回 null 无副作用，订单最终由兜底任务取消
