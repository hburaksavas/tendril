package dev.tendril.recorder;

import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.mock.MockProducerFactory;

/** Separate JVM, real Spring life cycle and agent, no broker required. */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
public class MessageSample {
    @Bean
    KafkaTemplate<String, String> kafkaTemplate() {
        return new KafkaTemplate<>(new MockProducerFactory<>(() ->
                new MockProducer<String, String>(true, null, new StringSerializer(), new StringSerializer())));
    }

    public static void main(String[] args) throws Exception {
        var app = SpringApplication.run(MessageSample.class, args);
        app.getBean(KafkaTemplate.class).send("orders", "order-7", "confirmed").get();
    }
}
