package com.example.bitcomputer.config;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * DLQ 가 없는 채로 requeue 를 켜 두면, 처리 못 하는 메시지(잘못된 result 타입·값 초과·DB 오류)가
 * 롤백 → 재전달 → 롤백을 무한 반복한다. {@link CertificateRabbitConfig} 는 자기 팩토리를
 * 만들지 않고 이 팩토리를 그대로 쓰므로, 한 번의 수정으로 검증·진단서 리스너 모두를 고친다.
 */
class ValidationRabbitConfigTest {

    @Test
    void listenerFactoryDoesNotRequeueRejectedMessages() {
        ValidationRabbitConfig config = new ValidationRabbitConfig();
        ConnectionFactory connectionFactory = mock(ConnectionFactory.class);
        SimpleRabbitListenerContainerFactory factory =
                config.rabbitListenerContainerFactory(connectionFactory, new Jackson2JsonMessageConverter());

        Boolean defaultRequeueRejected =
                (Boolean) ReflectionTestUtils.getField(factory, "defaultRequeueRejected");

        assertThat(defaultRequeueRejected).isFalse();
    }
}
