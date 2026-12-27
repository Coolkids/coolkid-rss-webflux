package com.coolkid.coolkidrss.controller;

import com.coolkid.coolkidrss.config.RedisConfig;
import com.coolkid.coolkidrss.task.impl.RssUpdateQueueJob;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.mongodb.core.ReactiveMongoOperations;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

class HealthControllerTest {
    @Test
    void startsWithBothRedisTemplates() {
        try (var context = new AnnotationConfigApplicationContext()) {
            var factory = mock(ReactiveRedisConnectionFactory.class);
            var beans = context.getBeanFactory();
            beans.registerSingleton("reactiveRedisTemplate", new RedisConfig().reactiveRedisTemplate(factory));
            beans.registerSingleton("reactiveStringRedisTemplate", new ReactiveStringRedisTemplate(factory));
            beans.registerSingleton("mongo", mock(ReactiveMongoOperations.class));
            beans.registerSingleton("scheduler", mock(ScheduledTaskHolder.class));
            beans.registerSingleton("queue", mock(RssUpdateQueueJob.class));
            context.register(HealthController.class);
            context.refresh();
            assertNotNull(context.getBean(HealthController.class));
        }
    }

    @Test
    void eachDependencyCanFailTheProbe() {
        assertEquals(200, HealthController.response(true, true, true).getStatusCode().value());
        for (String component : new String[]{"mongodb", "redis", "scheduler"}) {
            var result = HealthController.response(!component.equals("mongodb"),
                    !component.equals("redis"), !component.equals("scheduler"));
            assertEquals(503, result.getStatusCode().value());
            assertEquals("DOWN", result.getBody().get(component));
            assertEquals("DOWN", result.getBody().get("status"));
        }
    }

    @Test
    void missingFailedAndStalledProbesAreDown() {
        assertFalse(HealthController.check(Mono::empty).block());
        assertFalse(HealthController.check(() -> Mono.error(new IllegalStateException())).block());
        StepVerifier.create(HealthController.check(Mono::never)).expectNext(false).verifyComplete();
    }
}
