package com.elioo.flags.config;

import javax.sql.DataSource;

import org.ff4j.FF4j;
import org.ff4j.core.FeatureStore;
import org.ff4j.property.store.PropertyStore;
import org.ff4j.springjdbc.store.FeatureStoreSpringJdbc;
import org.ff4j.springjdbc.store.PropertyStoreSpringJdbc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * ff4j on Postgres (§5.6). The stores are ff4j's Spring-JDBC ones
 * ({@code org.ff4j:ff4j-store-springjdbc} 3.0.0, proved on Spring 7 by {@code SchemaIntegrationTest}):
 * they run on Spring's {@code JdbcTemplate} over the application's {@link DataSource}, so a store write
 * joins the surrounding Spring transaction, and its audit row with it. Their tables are unqualified;
 * every connection reads the {@code flags} schema first ({@code spring.datasource.hikari.schema}).
 *
 * <p>Liquibase owns the schema: nothing here calls {@code createSchema()}. ff4j itself never
 * evaluates a flag on the server, so its event audit (a row per check) is off and nothing is created
 * on a read of a missing feature.
 *
 * <p>ff4j and the console see only {@link #featureStore} and {@link #propertyStore}; the raw stores
 * stay beans of their own types, for the one that wraps them.
 */
@Configuration
public class Ff4jConfig {

    @Bean
    public FeatureStoreSpringJdbc ff4jFeatureStoreJdbc(DataSource dataSource) {
        return new FeatureStoreSpringJdbc(dataSource);
    }

    @Bean
    public PropertyStoreSpringJdbc ff4jPropertyStoreJdbc(DataSource dataSource) {
        return new PropertyStoreSpringJdbc(dataSource);
    }

    /** The feature store ff4j and the console use. */
    @Bean
    @Primary
    public FeatureStore featureStore(FeatureStoreSpringJdbc jdbc) {
        return jdbc;
    }

    /** The property store ff4j and the console use. */
    @Bean
    @Primary
    public PropertyStore propertyStore(PropertyStoreSpringJdbc jdbc) {
        return jdbc;
    }

    @Bean
    public FF4j ff4j(FeatureStore featureStore, PropertyStore propertyStore) {
        FF4j ff4j = new FF4j();
        ff4j.setFeatureStore(featureStore);
        ff4j.setPropertiesStore(propertyStore);
        ff4j.setEnableAudit(false);
        ff4j.setAutocreate(false);
        return ff4j;
    }
}
