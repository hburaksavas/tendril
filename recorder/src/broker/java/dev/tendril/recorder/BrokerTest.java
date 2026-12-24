package dev.tendril.recorder;

import com.sun.net.httpserver.HttpServer;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.*;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.listener.DefaultMessageListenerContainer;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.*;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class BrokerTest {
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private HttpServer server;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/events", exchange -> {
            events.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        System.setProperty("tendril.recorder.port", String.valueOf(server.getAddress().getPort()));
        System.setProperty("tendril.recorder.token", "test");
    }

    @AfterEach void stop() {
        server.stop(0);
        System.clearProperty("tendril.recorder.port");
        System.clearProperty("tendril.recorder.token");
    }

    private void verify(String transport) throws Exception {
        String first = events.poll(10, TimeUnit.SECONDS);
        String second = events.poll(10, TimeUnit.SECONDS);
        assertNotNull(first);
        assertNotNull(second);
        for (String event : new String[]{first, second}) {
            assertTrue(event.contains("\"transport\":\"" + transport + "\""), event);
            assertTrue(event.contains("orders"), event);
            assertTrue(event.contains("confirmed"), event);
        }
        assertNotEquals(first.contains("\"direction\":\"out\""), second.contains("\"direction\":\"out\""));
        if (transport.equals("kafka")) assertTrue((first + second).contains("\"consumerGroup\":\"demo\""));
    }

    @Test void activeMq() throws Exception {
        var connection = new ActiveMQConnectionFactory("vm://localtest?broker.persistent=false&broker.useJmx=false");
        var hooks = new JmsRecording();
        var container = new DefaultMessageListenerContainer();
        container.setConnectionFactory(connection);
        container.setDestinationName("orders");
        container.setMessageListener((jakarta.jms.MessageListener) message -> {});
        container.afterPropertiesSet();
        hooks.postProcessAfterInitialization(container, "consumer");
        try {
            container.start();
            var sender = (JmsTemplate) hooks.postProcessAfterInitialization(new JmsTemplate(connection), "producer");
            sender.convertAndSend("orders", "confirmed");
            verify("jms");
        } finally { container.destroy(); }
    }

    @Test void streamChannels() throws Exception {
        var hooks = new StreamRecording();
        for (String name : new String[]{"orders-in-0", "orders-out-0"}) {
            var channel = new org.springframework.integration.channel.DirectChannel();
            channel.subscribe(message -> {});
            hooks.postProcessAfterInitialization(channel, name);
            channel.send(new org.springframework.messaging.support.GenericMessage<>("confirmed"));
        }
        verify("stream");
    }

    @Test void kafka() throws Exception {
        var broker = new EmbeddedKafkaKraftBroker(1, 1, "orders");
        broker.afterPropertiesSet();
        try {
            var hooks = new KafkaRecording();
            var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
            factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(Map.of(
                    "bootstrap.servers", broker.getBrokersAsString(), "group.id", "demo",
                    "auto.offset.reset", "earliest"), new StringDeserializer(), new StringDeserializer()));
            hooks.postProcessBeforeInitialization(factory, "consumer");
            var listener = factory.createContainer("orders");
            listener.setupMessageListener((MessageListener<String, String>) record -> {});
            var producer = new DefaultKafkaProducerFactory<String, String>(Map.of("bootstrap.servers",
                    broker.getBrokersAsString()), new StringSerializer(), new StringSerializer());
            try {
                listener.start();
                var template = new KafkaTemplate<>(producer);
                hooks.postProcessBeforeInitialization(template, "producer");
                template.send("orders", "confirmed").get(15, TimeUnit.SECONDS);
                verify("kafka");
            } finally {
                listener.stop();
                producer.destroy();
            }
        } finally { broker.destroy(); }
    }
}
