package com.coolkid.coolkidrss.service.impl;

import com.coolkid.coolkidrss.entity.RssFeedRecord;
import org.bson.Document;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.Map;

@Service
public class UnreadStream {
    private final Sinks.Many<Long> changes = Sinks.many().multicast().directBestEffort();
    private final Flux<Map<String, Integer>> snapshots;

    public UnreadStream(ReactiveMongoTemplate mongo) {
        var counts = Aggregation.newAggregation(
                Aggregation.match(Criteria.where("record_readate").is(null).and("feed_id").ne(null)),
                Aggregation.group("feed_id").count().as("total"));
        // Share one query across readers. Periodic snapshots also cover writes from other instances.
        snapshots = Flux.merge(changes.asFlux(), Flux.interval(Duration.ZERO, Duration.ofSeconds(20)))
                .onBackpressureLatest()
                .concatMap(ignored -> mongo.aggregate(counts, RssFeedRecord.class, Document.class)
                        .collectMap(row -> row.get("_id").toString(), row -> row.getInteger("total")), 1)
                .replay(1).refCount(1);
    }

    public synchronized void refresh() {
        changes.tryEmitNext(0L);
    }

    public Flux<Map<String, Integer>> snapshots() {
        return snapshots;
    }
}
