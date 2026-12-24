package dev.tendril.recorder;

import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerEndpoint;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.RecordInterceptor;

import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class MessageRecordingTest {
    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private HttpServer ide;

    @BeforeEach
    void ide() throws Exception {
        ide = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ide.createContext("/events", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        ide.start();
        System.setProperty("tendril.recorder.port", String.valueOf(ide.getAddress().getPort()));
        System.setProperty("tendril.recorder.token", "t");
    }

    @AfterEach
    void stop() {
        ide.stop(0);
        System.clearProperty("tendril.recorder.port");
        System.clearProperty("tendril.recorder.token");
    }

    private String nextMessage() throws InterruptedException {
        while (true) {
            String event = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(event, "no message event reached the IDE");
            if (event.contains("\"kind\":\"message\"")) return event;
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void springInstallsBothAdaptersAndDeliversKafkaWithoutManualPostProcessing() throws Exception {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.register(RecorderAutoConfiguration.class);
            context.registerBean("ordersFactory", ConcurrentKafkaListenerContainerFactory.class, () -> {
                var factory = new ConcurrentKafkaListenerContainerFactory<Object, Object>();
                factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(Map.of()));
                return factory;
            });
            context.registerBean("rabbitFactory", SimpleRabbitListenerContainerFactory.class,
                    () -> new SimpleRabbitListenerContainerFactory());
            context.refresh();
            String status = MessageHooks.describe(context);
            assertTrue(status.contains("Kafka: batch, listener"), status);
            assertTrue(status.contains("RabbitMQ: listener"), status);
            var factory = context.getBean("ordersFactory", ConcurrentKafkaListenerContainerFactory.class);
            var container = factory.createContainer("orders");
            var getter = org.springframework.kafka.listener.AbstractMessageListenerContainer.class
                    .getDeclaredMethod("getRecordInterceptor");
            getter.setAccessible(true);
            var interceptor = (RecordInterceptor) getter.invoke(container);
            interceptor.intercept(new ConsumerRecord<>("orders", 0, 1L, "key", "value"), null);
            assertTrue(nextMessage().contains("\"destination\":\"orders\""));
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aKafkaListenerRecordReachesTheIde() throws Exception {
        var factory = new ConcurrentKafkaListenerContainerFactory<Object, Object>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(Map.of()));
        new KafkaRecording().postProcessBeforeInitialization(factory, "kafkaListenerContainerFactory");

        var container = factory.createContainer("orders");
        Method getter = org.springframework.kafka.listener.AbstractMessageListenerContainer.class.getDeclaredMethod("getRecordInterceptor");
        getter.setAccessible(true);
        RecordInterceptor interceptor = (RecordInterceptor) getter.invoke(container);
        assertNotNull(interceptor, "the container has no record interceptor");
        interceptor.intercept(new ConsumerRecord<>("orders", 0, 7L, "k1", "{\"id\":1}"), null);

        String event = nextMessage();
        assertTrue(event.contains("\"transport\":\"kafka\""), event);
        assertTrue(event.contains("\"destination\":\"orders\""), event);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aBatchOfKafkaRecordsReachesTheIdeAndTheApplicationsInterceptorStillRuns() throws Exception {
        var factory = new ConcurrentKafkaListenerContainerFactory<Object, Object>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(Map.of()));
        factory.setBatchListener(true);
        java.util.List<String> own = new java.util.ArrayList<>();
        factory.setBatchInterceptor(new org.springframework.kafka.listener.BatchInterceptor<>() {
            @Override
            public org.apache.kafka.clients.consumer.ConsumerRecords<Object, Object> intercept(
                    org.apache.kafka.clients.consumer.ConsumerRecords<Object, Object> records,
                    org.apache.kafka.clients.consumer.Consumer<Object, Object> consumer) {
                own.add("intercept");
                return records;
            }

            @Override
            public void success(org.apache.kafka.clients.consumer.ConsumerRecords<Object, Object> records,
                                org.apache.kafka.clients.consumer.Consumer<Object, Object> consumer) {
                own.add("success");
            }
        });
        new KafkaRecording().postProcessBeforeInitialization(factory, "kafkaListenerContainerFactory");

        var container = factory.createContainer("payments");
        Method getter = org.springframework.kafka.listener.AbstractMessageListenerContainer.class.getDeclaredMethod("getBatchInterceptor");
        getter.setAccessible(true);
        var interceptor = (org.springframework.kafka.listener.BatchInterceptor) getter.invoke(container);
        var partition = new org.apache.kafka.common.TopicPartition("payments", 0);
        var records = new org.apache.kafka.clients.consumer.ConsumerRecords<>(
                Map.of(partition, java.util.List.of(new ConsumerRecord<>("payments", 0, 1L, "k", "a"))));
        interceptor.intercept(records, null);
        interceptor.success(records, null);

        assertTrue(nextMessage().contains("\"destination\":\"payments\""));
        assertEquals(java.util.List.of("intercept", "success"), own);
    }

    @Test
    void aRabbitListenerMessageReachesTheIde() throws Exception {
        var factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(new CachingConnectionFactory("localhost"));
        new RabbitRecording().postProcessBeforeInitialization(factory, "rabbitListenerContainerFactory");

        var endpoint = new SimpleRabbitListenerEndpoint();
        endpoint.setQueueNames("orders");
        endpoint.setMessageListener(message -> { });
        AbstractMessageListenerContainer container = factory.createListenerContainer(endpoint);
        container.afterPropertiesSet();
        Method initialize = AbstractMessageListenerContainer.class.getDeclaredMethod("initialize");
        initialize.setAccessible(true);
        initialize.invoke(container);
        for (String flag : new String[]{"running", "active"}) { // as if started, without a broker
            var field = AbstractMessageListenerContainer.class.getDeclaredField(flag);
            field.setAccessible(true);
            field.setBoolean(container, true);
        }

        MessageProperties properties = new MessageProperties();
        properties.setConsumerQueue("orders");
        properties.setContentType("application/json");
        Method execute = AbstractMessageListenerContainer.class.getDeclaredMethod("executeListener", com.rabbitmq.client.Channel.class, Object.class);
        execute.setAccessible(true);
        execute.invoke(container, null, new Message("{\"id\":1}".getBytes(StandardCharsets.UTF_8), properties));

        String event = nextMessage();
        assertTrue(event.contains("\"transport\":\"rabbit\""), event);
        assertTrue(event.contains("\"destination\":\"orders\""), event);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aMessageKafkaTemplateSendsReachesTheIdeAndTheApplicationsListenerStillRuns() throws Exception {
        var producer = new org.apache.kafka.clients.producer.MockProducer<Object, Object>(true, null, // Kafka 3 and 4 both have this one
                (org.apache.kafka.common.serialization.Serializer) new org.apache.kafka.common.serialization.StringSerializer(),
                (org.apache.kafka.common.serialization.Serializer) new org.apache.kafka.common.serialization.StringSerializer());
        var template = new org.springframework.kafka.core.KafkaTemplate<Object, Object>(
                new org.springframework.kafka.mock.MockProducerFactory<>(() -> producer));
        java.util.List<String> own = new java.util.ArrayList<>();
        template.setProducerListener(new org.springframework.kafka.support.ProducerListener<>() {
            @Override
            public void onSuccess(org.apache.kafka.clients.producer.ProducerRecord<Object, Object> record,
                                  org.apache.kafka.clients.producer.RecordMetadata metadata) {
                own.add("success " + record.topic());
            }
        });
        new KafkaRecording().postProcessBeforeInitialization(template, "kafkaTemplate");

        template.send("invoices", "k7", "{\"total\":3}").get(5, TimeUnit.SECONDS);

        String event = nextMessage();
        assertTrue(event.contains("\"direction\":\"out\""), event);
        assertTrue(event.contains("\"destination\":\"invoices\""), event);
        assertTrue(event.contains("\"routingKey\":\"k7\""), event);
        assertTrue(event.contains("\"offset\":0"), event);
        assertEquals(java.util.List.of("success invoices"), own);
    }

    @Test
    void aMessageRabbitTemplatePublishesReachesTheIde() throws Exception {
        java.lang.reflect.InvocationHandler anything = (proxy, method, args) -> {
            Class<?> type = method.getReturnType();
            if (type == boolean.class) return method.getName().equals("isOpen"); // a plain open channel: no confirms
            if (type == int.class || type == long.class) return 0;
            if (type.isInterface()) return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{type}, (p, m, a) -> m.getReturnType() == boolean.class ? m.getName().equals("isOpen") : null);
            return null;
        };
        com.rabbitmq.client.Channel channel = (com.rabbitmq.client.Channel) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{com.rabbitmq.client.Channel.class}, anything);
        org.springframework.amqp.rabbit.connection.Connection connection = (org.springframework.amqp.rabbit.connection.Connection)
                java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{org.springframework.amqp.rabbit.connection.Connection.class},
                        (proxy, method, args) -> method.getName().equals("createChannel") ? channel : anything.invoke(proxy, method, args));
        org.springframework.amqp.rabbit.connection.ConnectionFactory factory = (org.springframework.amqp.rabbit.connection.ConnectionFactory)
                java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{org.springframework.amqp.rabbit.connection.ConnectionFactory.class},
                        (proxy, method, args) -> method.getName().equals("createConnection") ? connection : anything.invoke(proxy, method, args));
        var template = new org.springframework.amqp.rabbit.core.RabbitTemplate(factory);
        new RabbitRecording().postProcessAfterInitialization(template, "rabbitTemplate");

        template.convertAndSend("billing", "invoice.created", "{\"total\":3}");

        String event = nextMessage();
        assertTrue(event.contains("\"direction\":\"out\""), event);
        assertTrue(event.contains("\"destination\":\"billing\""), event);
        assertTrue(event.contains("\"routingKey\":\"invoice.created\""), event);
        assertTrue(event.contains("total"), event);
    }
}
