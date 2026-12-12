package com.zc.mybackdianping.listener;

import cn.hutool.core.lang.UUID;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zc.mybackdianping.entity.VoucherOrder;
import com.zc.mybackdianping.interceptor.TraceIdInterceptor;
import com.zc.mybackdianping.mapper.VoucherOrderMapper;
import com.zc.mybackdianping.service.IOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 对账兜底：消息在队列中被拒绝后丢弃（cancel 队列无死信）、broker 异常、服务宕机等
 * 导致超时订单未被取消时，由本任务最终收敛。
 * cancelOrder 的更新带 status=1 条件，因此与延迟消息并发执行也是幂等安全的。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OrderTimeoutReconcileJob {

    private final VoucherOrderMapper voucherOrderMapper;
    private final IOrderService orderService;

    @Value("${order.timeout.minutes:15}")
    private Integer orderTimeoutMinutes;

    @Scheduled(fixedDelay = 120_000, initialDelay = 120_000)
    public void cancelStaleOrders() {
        // 多留 2 分钟缓冲，让延迟消息先处理，只有漏网的才由这里补
        try {
            MDC.put(TraceIdInterceptor.TRACE_ID, "job-" + UUID.randomUUID().toString(true).substring(0, 8));
            LocalDateTime deadline = LocalDateTime.now().minusMinutes(orderTimeoutMinutes + 2L);
            List<VoucherOrder> orders = voucherOrderMapper.selectList(
                    new LambdaQueryWrapper<VoucherOrder>()
                            .select(VoucherOrder::getId)
                            .eq(VoucherOrder::getStatus, 1)
                            .lt(VoucherOrder::getCreateTime, deadline)
                            .last("LIMIT 100")
            );
            for (VoucherOrder order : orders) {
                try {
                    orderService.cancelOrder(order.getId(), true);
                    log.warn("对账兜底取消超时未支付订单：{}", order.getId());
                } catch (Exception e) {
                    log.error("对账兜底取消失败：{}", order.getId(), e);
                }
            }
        } finally {
            MDC.remove(TraceIdInterceptor.TRACE_ID);
        }
    }
}
