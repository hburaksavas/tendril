package dev.tendril.recorder;

import jakarta.jms.Message;
import jakarta.jms.TextMessage;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jms.config.JmsListenerContainerFactory;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.jms.listener.AbstractMessageListenerContainer;

/** Observe Spring JMS templates and listener containers, including ActiveMQ. */
final class JmsRecording extends MessageHooks implements BeanPostProcessor {
    @Override public Object postProcessAfterInitialization(Object bean, String name) {
        if (bean instanceof AbstractMessageListenerContainer container) attach(container);
        boolean factory = bean instanceof JmsListenerContainerFactory<?>;
        if (!factory && !(bean instanceof JmsTemplate)) return bean;
        try {
            ProxyFactory proxy = new ProxyFactory(bean);
            proxy.setProxyTargetClass(true);
            proxy.addAdvice((MethodInterceptor) call -> {
                String method = call.getMethod().getName();
                if (factory) {
                    Object result = call.proceed();
                    if (result instanceof AbstractMessageListenerContainer container) attach(container);
                    return result;
                }
                if (!method.equals("convertAndSend")) return call.proceed();
                Object[] args = call.getArguments();
                boolean explicit = args.length > 1 && (call.getMethod().getParameterTypes()[0] == String.class
                        || call.getMethod().getParameterTypes()[0] == jakarta.jms.Destination.class);
                Throwable failure = null;
                try { return call.proceed(); }
                catch (Throwable t) { failure = t; throw t; }
                finally {
                    try {
                        String destination = explicit ? String.valueOf(args[0]) : ((JmsTemplate) bean).getDefaultDestinationName();
                        capture("jms", true, destination == null ? "default" : destination, args[explicit ? 1 : 0], failure);
                    } catch (RuntimeException ignored) { }
                }
            });
            Object result = proxy.getProxy(bean.getClass().getClassLoader());
            installed.add(factory ? "factory" : "producer");
            return result;
        } catch (RuntimeException | LinkageError e) {
            failed.add(factory ? "factory" : "producer");
            return bean;
        }
    }

    private void attach(AbstractMessageListenerContainer container) {
        try {
            Object listener = container.getMessageListener();
            if (listener == null || listener instanceof Recorded) return;
            ProxyFactory wrapper = new ProxyFactory(listener);
            wrapper.addInterface(Recorded.class);
            wrapper.addAdvice((MethodInterceptor) call -> {
                if (!call.getMethod().getName().equals("onMessage") || !(call.getArguments()[0] instanceof Message m))
                    return call.proceed();
                Throwable failure = null;
                try { return call.proceed(); }
                catch (Throwable t) { failure = t; throw t; }
                finally {
                    try {
                        capture("jms", false, String.valueOf(m.getJMSDestination()), m instanceof TextMessage t ? t.getText() : m, failure);
                    } catch (Exception ignored) { }
                }
            });
            container.setMessageListener(wrapper.getProxy(getClass().getClassLoader()));
            installed.add("listener");
        } catch (RuntimeException | LinkageError e) { failed.add("listener"); }
    }
    interface Recorded { }
}
