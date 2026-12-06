package dev.tendril.recorder;

import dev.tendril.recorder.jpatest.Customer;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class DataConsoleTest {

    @Configuration
    static class App {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:console;DB_CLOSE_DELAY=-1", "sa", "");
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setPackagesToScan("dev.tendril.recorder.jpatest");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            Properties properties = new Properties();
            properties.setProperty("hibernate.hbm2ddl.auto", "create");
            factory.setJpaProperties(properties);
            return factory;
        }
    }

    static AnnotationConfigApplicationContext context;

    @BeforeAll
    static void start() {
        context = new AnnotationConfigApplicationContext(App.class);
        var em = context.getBean(EntityManagerFactory.class).createEntityManager();
        em.getTransaction().begin();
        Customer ada = new Customer(1L, "Ada", 3, null);
        em.persist(ada);
        em.persist(new Customer(2L, "Grace", 2, ada));
        em.getTransaction().commit();
        em.close();
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    private static Map<String, String> form(String... pairs) {
        Map<String, String> form = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            form.put(pairs[i], pairs[i + 1]);
        }
        return form;
    }

    @Test
    void parsesNamedAndPositionalParameters() {
        var parsed = SqlConsole.parse("select ':x', a::text from t where a = :id and b = ? -- :not\n and c = :id");
        assertEquals("select ':x', a::text from t where a = ? and b = ? -- :not\n and c = ?", parsed.sql());
        assertEquals(List.of("id", "1", "id"), parsed.names());
        assertEquals("select", Values.firstWord("/* hi */ -- x\n (SELECT 1)"));
        var numbered = SqlConsole.parse("select * from t where a = ?2 and b = ?1");
        assertEquals("select * from t where a = ? and b = ?", numbered.sql());
        assertEquals(List.of("2", "1"), numbered.names());
    }

    @Test
    void convertsTypedText() {
        assertEquals(42L, Values.guess("42"));
        assertEquals("42", Values.guess("'42'"));
        assertNull(Values.guess("null"));
        assertEquals(List.of(1L, 2L), Values.guess("[1, 2]"));
        assertEquals(java.time.LocalDate.of(2026, 12, 5), Values.convert("2026-12-05", java.time.LocalDate.class));
        assertEquals(7, Values.convert("7", Integer.class));
    }

    @Test
    void runsQueriesWithParametersAndLimits() throws Exception {
        String result = SqlConsole.run(context, form("sql", "select name, level from customer where level >= :min order by id;", "p.min", "2"));
        assertTrue(result.contains("\"columns\":[\"NAME\",\"LEVEL\"]"), result);
        assertTrue(result.contains("\"rows\":[[\"Ada\",\"3\"],[\"Grace\",\"2\"]]"), result);
        assertTrue(result.contains("\"truncated\":false"), result);

        String limited = SqlConsole.run(context, form("sql", "select id from customer order by id", "maxRows", "1"));
        assertTrue(limited.contains("\"rows\":[[\"1\"]]") && limited.contains("\"truncated\":true"), limited);
    }

    @Test
    void readOnlyRefusesWritesAndRollsBack() throws Exception {
        var refused = assertThrows(IllegalArgumentException.class,
                () -> SqlConsole.run(context, form("sql", "delete from customer")));
        assertTrue(refused.getMessage().contains("DELETE"));

        String updated = SqlConsole.run(context, form("sql", "update customer set level = 9 where id = ?", "p.1", "2", "write", "true"));
        assertTrue(updated.contains("\"updateCount\":1"), updated);
        SqlConsole.run(context, form("sql", "update customer set level = 2 where id = 2", "write", "true"));
    }

    @Test
    void missingParameterIsNamed() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> SqlConsole.run(context, form("sql", "select * from customer where id = :id")));
        assertEquals("No value for parameter :id", e.getMessage());
    }

    @Test
    void listsTablesColumnsAndIndexes() throws Exception {
        String tables = SqlConsole.schema(context, form());
        assertTrue(tables.contains("\"CUSTOMER\",\"BASE TABLE\"") || tables.contains("\"CUSTOMER\",\"TABLE\""), tables);
        assertTrue(tables.contains("\"dataSources\":[\"dataSource\"]"), tables);

        String customer = SqlConsole.schema(context, form("table", "CUSTOMER", "schema", "PUBLIC"));
        assertTrue(customer.contains("[\"ID\",\"BIGINT(64)\",\"not null\",\"primary key\",\"\"]"), customer);
        assertTrue(customer.contains("\"REFERRER_ID\",\"BIGINT(64)\",\"null\",\"\",\"CUSTOMER.ID\"]"), customer);
    }

    @Test
    void jpqlRendersEntitiesAndAssociations() {
        String result = JpqlConsole.run(context, form("jpql", "select c from Customer c where c.level <= :max order by c.id", "p.max", "3"));
        assertTrue(result.contains("\"columns\":[\"id\",\"level\",\"name\",\"referred\",\"referrer\"]"), result);
        assertTrue(result.contains("[\"2\",\"2\",\"Grace\",\"(not loaded)\",\"Customer#1"), result);
    }

    @Test
    void jpqlScalarsAndTuples() {
        String count = JpqlConsole.run(context, form("jpql", "select count(c) from Customer c"));
        assertTrue(count.contains("\"columns\":[\"value\"]") && count.contains("[[\"2\"]]"), count);
        String tuples = JpqlConsole.run(context, form("jpql", "select c.name, c.referrer from Customer c where c.id = ?1", "p.1", "2"));
        assertTrue(tuples.contains("\"columns\":[\"#1\",\"#2\"]") && tuples.contains("[[\"Grace\",\"Customer#1\"]]"), tuples);
    }

    @Test
    void jpqlUpdateNeedsWritesAndIsRolledBackOtherwise() {
        assertThrows(IllegalArgumentException.class,
                () -> JpqlConsole.run(context, form("jpql", "update Customer c set c.level = 0")));
        String done = JpqlConsole.run(context, form("jpql", "update Customer c set c.level = c.level where c.id = 1", "write", "true"));
        assertTrue(done.contains("\"updateCount\":1"), done);
    }

    @Test
    void redisValuesAreShownAsTextOnlyWhenTheyAreText() {
        assertEquals("héllo\n", RedisBrowser.Decoder.utf8("héllo\n".getBytes(StandardCharsets.UTF_8)));
        assertNull(RedisBrowser.Decoder.utf8(new byte[]{(byte) 0xac, (byte) 0xed, 0, 5}));
        var shown = new RedisBrowser.Decoder(context).value(new byte[]{(byte) 0xac, (byte) 0xed, 0, 5}, false);
        assertFalse(shown.editable());
        assertEquals("hex", shown.decodedBy());
    }

    @Test
    void theApplicationIsNamedByItsPropertyOrItsMainClass() {
        var named = new org.springframework.context.support.GenericApplicationContext();
        named.getEnvironment().getPropertySources().addFirst(
                new org.springframework.core.env.MapPropertySource("test", Map.of("spring.application.name", " orders ")));
        assertEquals("orders", ControlServer.applicationName(named));
        String unnamed = ControlServer.applicationName(new org.springframework.context.support.GenericApplicationContext());
        assertFalse(unnamed.isBlank() || unnamed.contains(" ") || unnamed.contains("."), unnamed);
        assertEquals(Config.instance(), Config.instance());
    }
}
