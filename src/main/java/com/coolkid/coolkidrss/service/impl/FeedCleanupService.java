package com.coolkid.coolkidrss.service.impl;

import com.coolkid.coolkidrss.entity.RssDlLog;
import com.coolkid.coolkidrss.entity.RssFeedInfo;
import com.coolkid.coolkidrss.entity.RssFeedRecord;
import com.coolkid.coolkidrss.entity.RssRuleInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

@Service
@RequiredArgsConstructor
@Slf4j
public class FeedCleanupService {
    private final ReactiveMongoTemplate mongo;

    Mono<Void> removeFeed(String feedId) {
        Query feed = query(where("feed_id").is(feedId));
        return mongo.remove(query(where("_id").is(feedId)), RssFeedInfo.class)
                .then(removeRecords(feedId))
                .then(mongo.remove(feed, RssDlLog.class))
                .then(detachRules(feedId))
                .then(Mono.defer(this::checkOrphanFeeds)
                        .onErrorResume(error -> {
                            log.warn("检查孤立订阅数据失败", error);
                            return Mono.empty();
                        }));
    }

    Mono<Void> removeRecords(String feedId) {
        return mongo.remove(query(where("feed_id").is(feedId)), RssFeedRecord.class).then();
    }

    private Mono<Void> detachRules(String feedId) {
        // 在同一次文档更新中解除绑定并停用失去最后一个订阅的规则，避免变为全局规则。
        var remaining = new Document("$setDifference", List.of("$feed_id", List.of(feedId)));
        var empty = new Document("$eq", List.of("$feed_id", List.of()));
        var disable = new Document("$and", List.of(empty, new Document("$eq", List.of("$status", 1))));
        var status = new Document("$cond", List.of(disable, 0, "$status"));
        return mongo.getCollection(mongo.getCollectionName(RssRuleInfo.class))
                .flatMap(collection -> Mono.from(collection.updateMany(new Document("feed_id", feedId),
                        List.of(new Document("$set", new Document("feed_id", remaining)),
                                new Document("$set", new Document("status", status))))))
                .then();
    }

    Mono<Void> checkOrphanFeeds() {
        Query ids = new Query();
        ids.fields().include("_id");
        return mongo.find(ids, RssFeedInfo.class).map(RssFeedInfo::getFeedId)
                .collect(Collectors.toSet())
                .flatMapMany(active -> Flux.just(RssFeedRecord.class, RssDlLog.class, RssRuleInfo.class)
                        .concatMap(type -> mongo.findDistinct(new Query(), "feed_id", type, String.class)
                                .filter(id -> !active.contains(id))
                                .doOnNext(id -> log.warn("发现孤立数据，集合:{}，feedId:{}", mongo.getCollectionName(type), id))))
                .then(countOrphanLogs().doOnNext(count -> log.warn("发现无对应条目的下载日志，数量:{}", count)))
                .then();
    }

    Mono<Integer> countOrphanLogs() {
        // 两条查询分别使用记录主键和订阅、标题联合索引，避免对每条日志执行客户端查询。
        return Flux.just(true, false).concatMap(byId -> {
            var lookup = new Document("from", mongo.getCollectionName(RssFeedRecord.class))
                    .append("localField", byId ? "record_id" : "feed_id")
                    .append("foreignField", byId ? "_id" : "feed_id")
                    .append("let", new Document("key", byId ? "$feed_id" : "$record_title"))
                    .append("pipeline", List.of(
                            new Document("$match", new Document("$expr", new Document("$eq",
                                    List.of(byId ? "$feed_id" : "$record_title", "$$key")))),
                            new Document("$limit", 1),
                            new Document("$project", new Document("_id", 1))))
                    .append("as", "records");
            var stages = List.of(
                    new Document("$match", new Document("record_id", byId ? new Document("$ne", null) : null)),
                    new Document("$lookup", lookup),
                    new Document("$match", new Document("records", List.of())),
                    new Document("$count", "total"));
            return mongo.getCollection(mongo.getCollectionName(RssDlLog.class))
                    .flatMapMany(collection -> collection.aggregate(stages))
                    .map(row -> row.getInteger("total"));
        }).reduce(Integer::sum);
    }

    Mono<Void> expire(String feedId, Date cutoff) {
        Query expired = query(where("feed_id").is(feedId).and("record_pubdate").lt(cutoff));
        expired.fields().include("_id").include("record_title");
        return mongo.find(expired, RssFeedRecord.class)
                .buffer(500)
                .concatMap(batch -> expireBatch(feedId, cutoff, batch))
                .then();
    }

    private Mono<Void> expireBatch(String feedId, Date cutoff, List<RssFeedRecord> batch) {
        var ids = batch.stream().map(RssFeedRecord::getRecordId).toList();
        var titles = batch.stream().map(RssFeedRecord::getRecordTitle).filter(Objects::nonNull)
                .collect(Collectors.toCollection(HashSet::new));
        // 旧日志没有记录 ID。同名条目仍被保留时，不能推断旧日志属于哪一条。
        Query retained = query(where("feed_id").is(feedId).and("record_title").in(titles)
                .andOperator(new Criteria().norOperator(where("record_pubdate").lt(cutoff))));
        return mongo.findDistinct(retained, "record_title", RssFeedRecord.class, String.class)
                .collectList()
                .flatMap(kept -> {
                    titles.removeAll(kept);
                    Criteria logs = where("feed_id").is(feedId).orOperator(
                            where("record_id").in(ids),
                            where("record_id").is(null).and("record_title").in(titles));
                    return mongo.remove(query(logs), RssDlLog.class);
                })
                .then(mongo.remove(query(where("feed_id").is(feedId).and("_id").in(ids)
                        .and("record_pubdate").lt(cutoff)), RssFeedRecord.class))
                .then();
    }
}
