package dev.tendril.recorder;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.InterceptableChannel;

/** Functional Spring Cloud Stream channels. Never change the message or the binding. */
final class StreamRecording extends MessageHooks implements BeanPostProcessor {
    @Override public Object postProcessAfterInitialization(Object bean, String name) {
        if (!(bean instanceof InterceptableChannel channel) || !name.matches(".+-(in|out)-[0-9]+")) return bean;
        boolean out = name.matches(".+-out-[0-9]+");
        try {
            channel.addInterceptor(new ChannelInterceptor() {
                @Override public void afterSendCompletion(Message<?> message, MessageChannel target, boolean sent, Exception error) {
                    capture("stream", out, name, message.getPayload(), error);
                }
            });
            installed.add(out ? "output" : "input");
        } catch (RuntimeException | LinkageError e) { failed.add("channel"); }
        return bean;
    }
}
