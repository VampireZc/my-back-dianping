package com.zc.mybackdianping.config.rocket;

import com.zc.mybackdianping.listener.ConsumerMq;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Slf4j
@Configuration
public class RocketMqConfig {

    @Value("${rocketmq.producer.group}")
    String producerGroupName;

    @Value("${rocketmq.name-server}")
    String nameServer;

    @Value("${rocketmq.producer.send-timeout-ms}")
    int sendTimeoutMs;

    @Value("${rocketmq.topic}")
    String topic;

    @Value("${rocketmq.producer.retry-times-when-send-failed}")
    int retryTimesWhenSendFailed;

    @Value("${rocketmq.consumer.group}")
    private String consumerGroup;

    @Value("${rocketmq.consumer.max-reconsume-times:3}")
    private int maxReconsumeTimes;

    @Autowired
    private ConsumerMq consumerMq;

    // 配置生成者
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQProducer config() {
        DefaultMQProducer producer = new DefaultMQProducer();
        producer.setProducerGroup(producerGroupName); // 设置生产者组名
        producer.setNamesrvAddr(nameServer); // 设置NameServer地址
        producer.setSendMsgTimeout(sendTimeoutMs); // 设置发送超时时间
        producer.setRetryTimesWhenSendFailed(retryTimesWhenSendFailed); // 设置发送失败重试次数
        return producer;
    }

    // 配置消费者
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQPushConsumer configConsumer() throws MQClientException { // 消费者
        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(consumerGroup);
        consumer.setNamesrvAddr(nameServer);
        consumer.setMaxReconsumeTimes(maxReconsumeTimes);
        consumer.subscribe(topic, "POST_PUBLISHED");
        consumer.registerMessageListener(consumerMq);
        consumer.setConsumeMessageBatchMaxSize(1); // 设置一次消费最大消息数
        return consumer;
    }

}
