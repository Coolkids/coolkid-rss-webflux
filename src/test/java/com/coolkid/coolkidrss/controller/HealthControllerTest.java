package com.coolkid.coolkidrss.controller;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class HealthControllerTest {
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
