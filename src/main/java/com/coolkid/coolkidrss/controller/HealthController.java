package com.coolkid.coolkidrss.controller;

import com.coolkid.coolkidrss.task.impl.RssUpdateQueueJob;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.ReactiveMongoOperations;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

@RestController
@RequiredArgsConstructor
public class HealthController {
    private final ReactiveMongoOperations mongo;
    private final ReactiveStringRedisTemplate redis;
    private final ScheduledTaskHolder scheduler;
    private final RssUpdateQueueJob queue;

    @GetMapping("/health")
    public Mono<ResponseEntity<Map<String, String>>> health() {
        var mongodb = check(() -> mongo.executeCommand("{ping: 1}")
                .map(reply -> reply.get("ok") instanceof Number ok && ok.intValue() == 1));
        var redisPing = check(() -> redis.execute(ReactiveRedisConnection::ping)
                .next().map("PONG"::equalsIgnoreCase));
        return Mono.zip(mongodb, redisPing, check(this::tasksHealthy))
                .map(result -> response(result.getT1(), result.getT2(), result.getT3()));
    }

    private Mono<Boolean> tasksHealthy() {
        // Spring also reports no next execution while a task is running.
        return scheduled() ? Mono.just(true) : Mono.delay(Duration.ofMillis(250)).map(tick -> scheduled());
    }

    private boolean scheduled() {
        var tasks = scheduler.getScheduledTasks();
        return queue.isPollingHealthy() && !tasks.isEmpty()
                && tasks.stream().allMatch(task -> task.nextExecution() != null);
    }

    static Mono<Boolean> check(Supplier<Mono<Boolean>> probe) {
        return Mono.defer(probe).subscribeOn(Schedulers.boundedElastic())
                .timeout(Duration.ofSeconds(3)).defaultIfEmpty(false).onErrorReturn(false);
    }

    static ResponseEntity<Map<String, String>> response(boolean mongo, boolean redis, boolean scheduler) {
        boolean healthy = mongo && redis && scheduler;
        return ResponseEntity.status(healthy ? 200 : 503).body(Map.of(
                "status", healthy ? "UP" : "DOWN",
                "mongodb", mongo ? "UP" : "DOWN",
                "redis", redis ? "UP" : "DOWN",
                "scheduler", scheduler ? "UP" : "DOWN"));
    }
}
