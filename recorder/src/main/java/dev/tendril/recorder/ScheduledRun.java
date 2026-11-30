package dev.tendril.recorder;

import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs a {@code @Scheduled} method now, on its own thread, as the scheduler would: through the task the application
 * registered for it when there is one (so proxies, {@code @Transactional} and the Actuator's last execution apply),
 * otherwise by calling the method on its bean (a task switched off with {@code cron = "-"}, or no
 * {@code @EnableScheduling}). Waits a short while for the result; a longer run keeps going in the background.
 */
final class ScheduledRun {

    static final long WAIT_SECONDS = 15;

    private ScheduledRun() {
    }

    /** Thrown when the method itself failed; the message says how, for the IDE to show. */
    static final class Failed extends RuntimeException {
        Failed(String message) {
            super(message);
        }
    }

    static String run(ApplicationContext context, Map<String, String> form) throws Exception {
        String className = form.getOrDefault("class", "");
        String methodName = form.getOrDefault("method", "");
        if (className.isEmpty() || methodName.isEmpty()) {
            throw new IllegalArgumentException("no class or method");
        }
        Runnable task = registered(context, className, methodName);
        String note = "";
        if (task == null) {
            task = direct(context, className, methodName);
            note = " (not scheduled in the application, so it was called on the bean)";
        }
        return runAndWait(task, WAIT_SECONDS, TimeUnit.SECONDS) + note;
    }

    /** Runs [task] on a new thread and waits up to [wait] for it: "Finished in 12 ms", or [Failed]. */
    static String runAndWait(Runnable task, long wait, TimeUnit unit) throws InterruptedException {
        FutureTask<Void> future = new FutureTask<>(task, null);
        Thread thread = new Thread(future, "tendril-run-scheduled");
        thread.setDaemon(true);
        long start = System.nanoTime();
        thread.start();
        try {
            future.get(wait, unit);
            return "Finished in " + millis(start) + " ms";
        } catch (TimeoutException e) {
            return "Started; still running after " + unit.toSeconds(wait) + " s";
        } catch (ExecutionException e) {
            Throwable cause = unwrap(e);
            throw new Failed("Failed after " + millis(start) + " ms: " + cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
        }
    }

    /** The task the scheduler holds for the method, or null when it scheduled none. */
    static Runnable registered(ApplicationContext context, String className, String methodName) {
        String name = className + "." + methodName;
        return context.getBeanProvider(ScheduledTaskHolder.class).orderedStream()
                .flatMap(holder -> holder.getScheduledTasks().stream())
                .map(ScheduledTask::getTask)
                .map(t -> t.getRunnable())
                .filter(runnable -> matches(runnable, className, methodName, name))
                .findFirst().orElse(null);
    }

    private static boolean matches(Runnable runnable, String className, String methodName, String name) {
        if (runnable instanceof ScheduledMethodRunnable method) {
            return method.getMethod().getName().equals(methodName)
                    && method.getMethod().getDeclaringClass().getName().equals(className);
        }
        // Spring 6.2 wraps it to track the outcome; the wrapper describes itself as the method it runs
        return name.equals(runnable.toString());
    }

    /** Calls the method on the one bean of its class (or statically), the way ScheduledMethodRunnable does. */
    static Runnable direct(ApplicationContext context, String className, String methodName) throws Exception {
        Class<?> type = ClassUtils.forName(className, context.getClassLoader());
        Method method = type.getDeclaredMethod(methodName);
        Object bean = null;
        if (!Modifier.isStatic(method.getModifiers())) {
            String[] names = context.getBeanNamesForType(type);
            if (names.length == 0) {
                throw new IllegalStateException("no bean of " + type.getSimpleName() + " in the application");
            }
            if (names.length > 1) {
                throw new IllegalStateException(names.length + " beans of " + type.getSimpleName() + " in the application");
            }
            bean = context.getBean(names[0]);
            method = AopUtils.selectInvocableMethod(method, bean.getClass());
        }
        ReflectionUtils.makeAccessible(method);
        Method invocable = method;
        Object target = bean;
        return () -> {
            try {
                invocable.invoke(target);
            } catch (InvocationTargetException e) {
                throw new UndeclaredThrowableException(e.getTargetException());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while ((current instanceof ExecutionException || current instanceof UndeclaredThrowableException
                || current instanceof InvocationTargetException) && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static long millis(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
