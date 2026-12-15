package com.minilambda;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.TimeZone;

/**
 * Entry point. {@code @SpringBootApplication} makes Spring scan this package and its
 * sub-packages for components (controllers, services, ...) and create one instance (bean) of each.
 * {@code @ConfigurationPropertiesScan} does the same for {@link MiniLambdaProperties}.
 * {@code @EnableScheduling} switches on {@code @Scheduled} methods, see Reaper.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class MiniLambdaApplication {

    public static void main(String[] args) {
        // Work in UTC whatever the machine is set to. This is not only tidiness: the PostgreSQL
        // driver sends the JVM's timezone when it connects, and Windows in India reports the old
        // name "Asia/Calcutta", which the postgres Docker image rejects. Must come before Spring
        // starts, because starting Spring opens database connections.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(MiniLambdaApplication.class, args);
    }
}
