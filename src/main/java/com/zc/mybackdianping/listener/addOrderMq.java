package com.zc.mybackdianping.listener;

import com.rabbitmq.client.Channel;
import com.zc.mybackdianping.config.rabblt.RabbitCancelConfig;
import com.zc.mybackdianping.entity.VoucherOrder;
import com.zc.mybackdianping.service.Impl.Voucher3OrderServiceImpl;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
@RequiredArgsConstructor
@Slf4j
public class addOrderMq {

    private final Voucher3OrderServiceImpl voucher3OrderService;

    // 监听秒杀订单消息，开始创建订单
    @RabbitListener(
//            bindings = @QueueBinding(
//                    value = @Queue(RabbitCancelConfig.SECKILL_QUEUE),
//                    exchange = @Exchange(RabbitCancelConfig.SECKILL_EXCHANGE),
//                    key = RabbitCancelConfig.SECKILL_ROUTING_KEY
//            )

            queues = RabbitCancelConfig.SECKILL_QUEUE,
            containerFactory = "orderListenerContainerFactory"
    )
    public void onAddOrderListener(
            VoucherOrder order,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag

    ) throws IOException {
        log.info("收到订单消息：{}", order);
        try {
            voucher3OrderService.handleSeckillOrder(order);   // 下游完全复用，一行不改
            channel.basicAck(deliveryTag, false);

        }catch (Exception e){
            log.error("处理订单消息失败：{}", order, e);
            channel.basicNack(deliveryTag, false, false);
        }
    }

}
