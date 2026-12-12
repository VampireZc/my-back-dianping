package com.zc.mybackdianping.config;

import cn.hutool.core.lang.UUID;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.zc.mybackdianping.dto.MsgOutBox;
import com.zc.mybackdianping.interceptor.TraceIdInterceptor;
import com.zc.mybackdianping.mapper.MsgOutboxMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxSender {
    private static final int PENDING = 0, // 待发送
            SENT = 1, // 已发送待确认
            CONFIRMED = 2, // 已确认
            RETRY = 3, // 重试
            DEAD = 4;// 放弃

    private static final int MAX_RETRY = 5; // 最大重试次数

    private final MsgOutboxMapper msgOutboxMapper;
    private final RabbitTemplate rabbitTemplate;

    // 补偿轮询周期，同时作为重试退避基数
    @Value("${outbox.compensate-ms:120000}")
    private long compensateMs;

    private long compensateSeconds() {
        return Math.max(compensateMs / 1000, 10L);
    }

    public void saveAndSend(
            String bizId,
            String exchange,
            String routingKey,
            String body
    ){
        // 构建消息对象
        MsgOutBox msg = MsgOutBox.builder()
                .bizId(bizId)
                .exchange(exchange)
                .routingKey(routingKey)
                .body(body)
                .status(PENDING)
                .retry(0)
                .nextTime(LocalDateTime.now())
                .build();

        try {
            msgOutboxMapper.insert(msg);
        } catch (DuplicateKeyException e) {
            // 同一业务已记录过（如重复下单消息重放），沿用已有记录，不算失败
            log.warn("消息已存在，跳过重复记录，bizId={}", bizId);
            return;
        }
        // 其余异常（表不存在、连接失败等）不吞掉：直接抛出使业务事务回滚，
        // 避免出现“订单建成但消息没落库”的静默丢失

        if (TransactionSynchronizationManager.isSynchronizationActive()){ // 如果当前存在事务
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() { // 事务提交后执行
                            deliver(msg);
                        }
                    }
            );
        }else {
            deliver(msg);
        }

    }

    // 补偿：只作为“事务提交后立即投递”的兜底，周期由 outbox.compensate-ms 控制（默认 2 分钟）
    @Scheduled(fixedDelayString = "${outbox.compensate-ms:120000}", initialDelayString = "${outbox.compensate-ms:150000}")
    public void compensate(){
        MDC.put(TraceIdInterceptor.TRACE_ID, "job-" + UUID.randomUUID().toString(true).substring(0, 8));
        try {
            List<MsgOutBox> list = msgOutboxMapper.selectList(
                    new LambdaQueryWrapper<MsgOutBox>()
                            .in(MsgOutBox::getStatus, PENDING, SENT, RETRY)
                            .le(MsgOutBox::getNextTime, LocalDateTime.now())
                            .lt(MsgOutBox::getRetry, MAX_RETRY)
                            .last("LIMIT 100")
            );
            for (MsgOutBox msg : list) {
                deliver(msg);
            }
        } finally {
            MDC.remove(TraceIdInterceptor.TRACE_ID);
        }
    }

    /**
     * 清理已确认的历史消息：否则表只增不减，索引和写入都会逐步变慢。
     * DEAD（超限放弃）保留供排查，不删。
     */
    @Scheduled(cron = "0 30 3 * * ?")
    public void cleanConfirmed(){
        int rows = msgOutboxMapper.delete(new LambdaQueryWrapper<MsgOutBox>()
                .eq(MsgOutBox::getStatus, CONFIRMED)
                .lt(MsgOutBox::getCreateTime, LocalDateTime.now().minusDays(7))
                .last("LIMIT 2000"));
        if (rows > 0) {
            log.info("清理已确认消息 {} 条", rows);
        }
    }

    private void deliver(MsgOutBox msg){
        // 第 1 步：抢占这条消息。抢不到（返回 0 行）说明别的线程/实例正在发，直接放
        if (occupy(msg) == 0) {
            log.debug("消息已被抢占，跳过：id={}", msg.getId());
            return;
        }

        CorrelationData cd = new CorrelationData(String.valueOf(msg.getId()));
        try {
            // 第 2 步：发送。body 存的是字符串，必须转回 Long，否则消费端按 Long 接收会转换失
            rabbitTemplate.convertAndSend(
                    msg.getExchange(),
                    msg.getRoutingKey(),
                    Long.valueOf(msg.getBody()),
                    cd
            );

            // 第 3 步：等 broker 回执，最多 3 秒；拿不到 ack 说明没到交换机
            CorrelationData.Confirm confirm = cd.getFuture().get(3, TimeUnit.SECONDS);
            if (confirm == null || !confirm.ack()){
                fail(msg, "broker 未确认：" + (confirm == null ? "回执为空" : confirm.reason()));
                return;
            }

            // 第 4 步：交换机 ack 了，但要再看有没有被退回（没有任何队列匹配这个 routingKey)
            ReturnedMessage returned = cd.getReturned();
            if (returned != null) {
                fail(msg, "消息被退回，routingKey=" + returned.getRoutingKey() + "，" + returned.getReplyText());
                return;
            }

            // 第 5 步：更新消息状态为已确认
            msg.setStatus(CONFIRMED);
            msgOutboxMapper.updateById(msg);
            log.info("消息发送成功，bizId={}", msg.getBizId());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(msg, "等待回执被中断");
        } catch (Exception e) {
            fail(msg, e.getMessage());
            log.error("发送消息失败，bizId={}", msg.getBizId(), e);
        }

    }

    private int occupy(MsgOutBox msg) {
        LocalDateTime now = LocalDateTime.now();
        return msgOutboxMapper.update(null, new LambdaUpdateWrapper<MsgOutBox>()
                .set(MsgOutBox::getStatus, SENT)
                .set(MsgOutBox::getNextTime, now.plusSeconds(30))
                // id = ? AND (status IN (PENDING, RETRY) OR (status = SENT AND next_time <= now))
                .eq(MsgOutBox::getId, msg.getId())
                .and(
                        w-> w.in(MsgOutBox::getStatus, PENDING, RETRY)
                                .or(s-> s.eq(MsgOutBox::getStatus, SENT)
                                        .le(MsgOutBox::getNextTime, now))

                )
        );
    }

    private void fail(MsgOutBox msg, String err) {
        int retry = (msg.getRetry() == null ? 0 : msg.getRetry()) + 1;
        msg.setStatus(retry >= MAX_RETRY ? DEAD : RETRY);
        msg.setRetry(retry);
        msg.setNextTime(LocalDateTime.now().plusSeconds(compensateSeconds() * retry)); // 退避：与补偿周期联动
        msg.setErr(err == null ? "未知错误" : err.substring(0, Math.min(err.length(), 200)));
        msgOutboxMapper.updateById(msg);
        if (retry >= MAX_RETRY) {
            log.error("消息超过最大重试次数，需人工处理，bizId={}", msg.getBizId());
        }
    }
}
