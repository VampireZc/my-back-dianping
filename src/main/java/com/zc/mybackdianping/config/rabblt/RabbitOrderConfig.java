package com.zc.mybackdianping.config.rabblt;

import org.springframework.amqp.core.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.zc.mybackdianping.config.rabblt.RabbitCancelConfig.*;

@Configuration
public class RabbitOrderConfig {
    private static final String SECKILL_DLX_EXCHANGE = "seckill-dlx-exchange";
    private static final String SECKILL_DLX_QUEUE = "seckill-dlx-queue";
    private static final String SECKILL_DLX_KEY = "seckill.dlx";

    @Bean
    public DirectExchange seckillExchange(){
        return new DirectExchange(SECKILL_EXCHANGE, true,false);
    }

    @Bean
    public Binding seckillBinding() { // 绑定
        return BindingBuilder.bind(seckillQueue()).to(seckillExchange()).with(SECKILL_ROUTING_KEY);
    }

    @Bean
    public Queue seckillQueue() {
        return QueueBuilder.durable(SECKILL_QUEUE)
                .withArgument("x-dead-letter-exchange", SECKILL_DLX_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", SECKILL_DLX_KEY)
                .build();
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
}
