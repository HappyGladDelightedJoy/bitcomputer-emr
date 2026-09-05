package com.example.bitcomputer.config;

import org.springframework.amqp.core.Queue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 진단서 job 큐. RabbitTemplate · MessageConverter · 리스너 팩토리는
 * {@link ValidationRabbitConfig} 의 것을 그대로 쓴다 - 여기서 다시 만들면
 * 같은 타입 빈이 둘이 돼 주입이 모호해진다. AI 게이트도 같다.
 */
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Configuration
public class CertificateRabbitConfig {

    @Bean
    public Queue certificateRequestQueue(
            @Value("${certificate.rabbitmq.request-queue:certificate.document.request}") String queueName) {
        return new Queue(queueName, true);
    }

    @Bean
    public Queue certificateResultQueue(
            @Value("${certificate.rabbitmq.result-queue:certificate.document.result}") String queueName) {
        return new Queue(queueName, true);
    }
}
