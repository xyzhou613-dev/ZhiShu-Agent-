package com.bemodel.compute;

import com.bemodel.seed.DataSeeder;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ComputeProfileTest {
    @Test
    void usesItsOwnSchemaWithoutMedicalInitialization() throws Exception {
        String config = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/application-compute.yml.example"), StandardCharsets.UTF_8);
        String migration = new ClassPathResource("db/compute-platform/V1__platform_schema.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        assertTrue(config.contains("classpath:db/compute-platform"));
        assertTrue(config.contains("/${COMPUTE_MYSQL_DATABASE:bemodel_compute_platform}?"));
        var yaml = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        yaml.setResources(new org.springframework.core.io.FileSystemResource("src/main/resources/application-compute.yml.example"));
        String url = yaml.getObject().getProperty("spring.datasource.url");
        var properties = new org.springframework.core.env.MutablePropertySources();
        var resolver = new org.springframework.core.env.PropertySourcesPropertyResolver(properties);
        assertTrue(resolver.resolveRequiredPlaceholders(url).contains("/bemodel_compute_platform?"));
        properties.addFirst(new org.springframework.core.env.MapPropertySource("test-override", java.util.Map.of("COMPUTE_MYSQL_DATABASE", "isolated_platform")));
        assertTrue(resolver.resolveRequiredPlaceholders(url).contains("/isolated_platform?"));
        assertFalse(migration.matches("(?is).*\\b(?:INSERT INTO|CREATE DATABASE|demo_his\\.)\\b.*"));
        assertArrayEquals(new String[]{"!compute"}, DataSeeder.class.getAnnotation(Profile.class).value());
    }
}
