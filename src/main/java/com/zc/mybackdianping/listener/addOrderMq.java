package com.zc.mybackdianping.listener;

import com.zc.mybackdianping.config.RabbitConfig;
import com.zc.mybackdianping.entity.VoucherOrder;
import com.zc.mybackdianping.service.Impl.Voucher3OrderServiceImpl;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class addOrderMq {

    private final Voucher3OrderServiceImpl voucher3OrderService;

    // 监听秒杀订单消息，开始创建订单
    @RabbitListener(
            bindings = @QueueBinding(
                    value = @Queue(RabbitConfig.SECKILL_QUEUE),
                    exchange = @Exchange(RabbitConfig.SECKILL_EXCHANGE),
                    key = RabbitConfig.SECKILL_ROUTING_KEY
            )
    )
    public void onAddOrderListener(VoucherOrder order){
        log.info("收到订单消息：{}", order);
        voucher3OrderService.handleSeckillOrder(order);   // 下游完全复用，一行不改
    }

}
