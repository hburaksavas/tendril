package dev.tendril.recorder;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Parameter;
import jakarta.persistence.PersistenceUnitUtil;
import jakarta.persistence.Query;
import jakarta.persistence.metamodel.Attribute;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.SingularAttribute;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * JPQL through the application's own {@link EntityManagerFactory}, in a transaction of its own that is rolled back
 * unless the IDE allows writes. Parameters ({@code :name}, {@code ?1}) come as {@code p.name} / {@code p.1} text and
 * are converted to the type the query expects. An entity row becomes one column per attribute; an association shows
 * the type and id of what it points at, and whether it is loaded.
 */
final class JpqlConsole {

    private JpqlConsole() {
    }

    static EntityManagerFactory factory(ApplicationContext context, String name) {
        Map<String, EntityManagerFactory> all = context.getBeansOfType(EntityManagerFactory.class);
        if (all.isEmpty()) {
            throw new IllegalStateException("The application has no JPA EntityManagerFactory");
        }
        if (name != null && !name.isEmpty() && all.containsKey(name)) {
            return all.get(name);
        }
        EntityManagerFactory unique = context.getBeanProvider(EntityManagerFactory.class).getIfUnique();
        return unique != null ? unique : new TreeMap<>(all).firstEntry().getValue();
    }

    static String run(ApplicationContext context, Map<String, String> form) {
        String jpql = form.getOrDefault("jpql", "").strip();
        while (jpql.endsWith(";")) {
            jpql = jpql.substring(0, jpql.length() - 1).strip();
        }
        if (jpql.isEmpty()) {
            throw new IllegalArgumentException("No query");
        }
        boolean write = "true".equals(form.get("write"));
        String first = Values.firstWord(jpql);
        boolean update = first.equals("update") || first.equals("delete") || first.equals("insert");
        if (update && !write) {
            throw new IllegalArgumentException("Read-only: allow writes to run " + first.toUpperCase());
        }
        int maxRows = SqlConsole.parseInt(form.get("maxRows"), SqlConsole.DEFAULT_MAX_ROWS);
        EntityManagerFactory factory = factory(context, form.get("unit"));

        long start = System.nanoTime();
        EntityManager em = factory.createEntityManager();
        try {
            em.getTransaction().begin();
            Query query = em.createQuery(jpql);
            query.setHint("jakarta.persistence.query.timeout", Values.TIMEOUT_SECONDS * 1000);
            if (!write) {
                query.setHint("org.hibernate.readOnly", true);
            }
            bind(query, form);
            Json out = Json.object();
            if (update) {
                out.num("updateCount", query.executeUpdate());
            } else {
                query.setMaxResults(maxRows + 1);
                List<?> result = query.getResultList();
                rows(result, maxRows, factory, out);
            }
            if (write) {
                em.getTransaction().commit();
            }
            return out.num("millis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).build();
        } finally {
            if (em.getTransaction().isActive()) {
                em.getTransaction().rollback();
            }
            em.close();
        }
    }

    private static void bind(Query query, Map<String, String> form) {
        for (Parameter<?> parameter : query.getParameters()) {
            String key = parameter.getName() != null ? parameter.getName() : String.valueOf(parameter.getPosition());
            String text = form.get("p." + key);
            if (text == null) {
                throw new IllegalArgumentException("No value for parameter " + (parameter.getName() != null ? ":" : "?") + key);
            }
            Object value = Values.convert(text, parameter.getParameterType());
            if (parameter.getName() != null) {
                query.setParameter(parameter.getName(), value);
            } else {
                query.setParameter(parameter.getPosition(), value);
            }
        }
    }

    /** The result as a table: entity attributes as columns, or one column per selected item. */
    static void rows(List<?> result, int maxRows, EntityManagerFactory factory, Json out) {
        boolean truncated = result.size() > maxRows;
        List<?> shown = truncated ? result.subList(0, maxRows) : result;
        PersistenceUnitUtil util = factory.getPersistenceUnitUtil();

        Object sample = shown.stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
        EntityType<?> entity = sample == null || sample instanceof Object[] ? null : entityType(factory, sample);
        List<String> columns = new ArrayList<>();
        List<List<String>> rows = new ArrayList<>();
        if (entity != null) {
            List<Attribute<?, ?>> attributes = attributes(entity);
            attributes.forEach(a -> columns.add(a.getName()));
            for (Object row : shown) {
                List<String> cells = new ArrayList<>();
                for (Attribute<?, ?> attribute : attributes) {
                    cells.add(attributeText(row, attribute, util, factory));
                }
                rows.add(cells);
            }
        } else {
            int width = sample instanceof Object[] array ? array.length : 1;
            for (int i = 1; i <= width; i++) {
                columns.add(width == 1 ? "value" : "#" + i);
            }
            for (Object row : shown) {
                List<String> cells = new ArrayList<>();
                Object[] items = row instanceof Object[] array ? array : new Object[]{row};
                for (Object item : items) {
                    cells.add(itemText(item, util, factory));
                }
                rows.add(cells);
            }
        }
        out.raw("columns", Json.strings(columns)).raw("rows", Json.rows(rows)).bool("truncated", truncated);
    }

    private static EntityType<?> entityType(EntityManagerFactory factory, Object value) {
        Class<?> type = value.getClass();
        while (type != null && type != Object.class) {
            for (EntityType<?> e : factory.getMetamodel().getEntities()) {
                if (e.getJavaType() == type) {
                    return e;
                }
            }
            type = type.getSuperclass(); // a Hibernate proxy subclasses the entity
        }
        return null;
    }

    /** The id first, then the other attributes by name. */
    private static List<Attribute<?, ?>> attributes(EntityType<?> entity) {
        List<Attribute<?, ?>> all = new ArrayList<>(entity.getAttributes());
        all.sort(Comparator.<Attribute<?, ?>, Boolean>comparing(a -> !(a instanceof SingularAttribute<?, ?> s && s.isId()))
                .thenComparing(Attribute::getName));
        return all;
    }

    private static String attributeText(Object row, Attribute<?, ?> attribute, PersistenceUnitUtil util, EntityManagerFactory factory) {
        if (!util.isLoaded(row, attribute.getName())) {
            if (attribute.isCollection()) {
                return "(not loaded)";
            }
        }
        Object value = read(row, attribute.getJavaMember());
        if (attribute.isCollection()) {
            return value instanceof Collection<?> c ? "[" + c.size() + " items]"
                    : value instanceof Map<?, ?> m ? "[" + m.size() + " entries]" : Values.show(value);
        }
        if (attribute.isAssociation()) {
            return value == null ? null : reference(value, util, factory) + (util.isLoaded(value) ? "" : " (not loaded)");
        }
        return Values.show(value);
    }

    private static String itemText(Object item, PersistenceUnitUtil util, EntityManagerFactory factory) {
        if (item != null && entityType(factory, item) != null) {
            return reference(item, util, factory);
        }
        return Values.show(item);
    }

    /** {@code Customer#12}. */
    private static String reference(Object entity, PersistenceUnitUtil util, EntityManagerFactory factory) {
        EntityType<?> type = entityType(factory, entity);
        String name = type != null ? type.getName() : entity.getClass().getSimpleName();
        Object id;
        try {
            id = util.getIdentifier(entity);
        } catch (RuntimeException e) {
            id = "?";
        }
        return name + "#" + id;
    }

    private static Object read(Object target, Member member) {
        try {
            if (member instanceof Field field) {
                field.setAccessible(true);
                return field.get(target);
            }
            if (member instanceof Method method) {
                method.setAccessible(true);
                return method.invoke(target);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "(" + e.getClass().getSimpleName() + ")";
        }
        return null;
    }
}
