package com.example.bitcomputer.config;

import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

/**
 * AI 가 켜져 있을 때만 구성한다(DR 구성에서는 이 배선 전체가 사라진다).
 *
 * <p>{@code matchIfMissing = true} 다 — 값이 없으면 켠다. 설정 실수 하나로
 * 전체 배포의 AI 가 조용히 사라지는 쪽보다, 끄는 것이 명시적 선택이어야 한다
 * ({@link AiFeatures} 참고).
 */
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Configuration
public class ValidationRabbitConfig {

    @Bean
    public Queue validationRequestQueue(
            @Value("${validation.rabbitmq.request-queue:validation.prescription.request}") String queueName) {
        return new Queue(queueName, true);
    }

    @Bean
    public Queue validationResultQueue(
            @Value("${validation.rabbitmq.result-queue:validation.prescription.result}") String queueName) {
        return new Queue(queueName, true);
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory, MessageConverter jsonMessageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(jsonMessageConverter);
        return template;
    }

    /**
     * 검증·진단서 결과 큐가 함께 쓰는 팩토리다({@link CertificateRabbitConfig} 는 자기 팩토리를
     * 따로 만들지 않는다). DLQ 가 없으므로 처리하지 못한 메시지를 requeue 하면
     * 롤백 → 재전달 → 롤백이 무한 반복된다. requeue 를 꺼서 실패한 메시지는 컨테이너가
     * 버리고 로그만 남긴다 - job 은 종료 상태가 아니게 남고, 정합성 점검
     * (validation_stuck·certificate sweeper)으로 드러난다.
     */
    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            MessageConverter jsonMessageConverter) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(jsonMessageConverter);
        factory.setDefaultRequeueRejected(false);
        return factory;
    }
}
