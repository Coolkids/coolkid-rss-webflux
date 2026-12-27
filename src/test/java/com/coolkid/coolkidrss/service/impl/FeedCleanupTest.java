package com.coolkid.coolkidrss.service.impl;

import com.coolkid.coolkidrss.entity.*;
import com.mongodb.reactivestreams.client.MongoClients;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "RSS_TEST_MONGO", matches = "mongodb://127[.]0[.]0[.]1:[0-9]+")
class FeedCleanupTest {
    @Test
    void manualCleanupRespectsScopeAndShanghaiMidnight() {
        try (var client = MongoClients.create(System.getenv("RSS_TEST_MONGO"))) {
            var database = client.getDatabase("cleanup_" + UUID.randomUUID());
            var mongo = new ReactiveMongoTemplate(client, database.getName());
            var service = new RssDlInfoServiceImpl(null, null, mongo, List.of(), null);
            try {
                var before = LocalDate.of(2025, 1, 1);
                long midnight = before.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
                var old = log("old", "a", "record", "same");
                var other = log("other", "b", "record2", "same");
                var kept = log("kept", "a", "record", "same");
                old.setDlDate(new Date(midnight - 1));
                other.setDlDate(new Date(midnight - 1));
                kept.setDlDate(new Date(midnight));
                mongo.insertAll(List.of(old, other, kept)).then().block();
                assertThrows(IllegalArgumentException.class, () -> service.cleanLogs("", before).block());
                assertThrows(IllegalArgumentException.class, () -> service.cleanLogs("*", LocalDate.MAX).block());
                assertEquals(1L, service.cleanLogs("a", before).block());
                assertEquals(0L, service.cleanLogs("a", before).block());
                assertEquals(1L, service.cleanLogs("*", before).block());
                assertEquals("kept", mongo.findAll(RssDlLog.class).single().block().getLogId());
            } finally {
                Mono.from(database.drop()).block();
            }
        }
    }

    @Test
    void expiresAndDeletesWithinFeedOnly() {
        try (var client = MongoClients.create(System.getenv("RSS_TEST_MONGO"))) {
            var database = client.getDatabase("cleanup_" + UUID.randomUUID());
            var mongo = new ReactiveMongoTemplate(client, database.getName());
            var cleanup = new FeedCleanupService(mongo);
            try {
                for (String id : List.of("a", "b")) {
                    var feed = new RssFeedInfo();
                    feed.setFeedId(id);
                    mongo.insert(feed).block();
                }
                mongo.insertAll(List.of(record("old", "a", "same", 1), record("keep", "a", "same", 2),
                        record("other", "b", "same", 1), record("expired", "a", "unique", 1),
                        record("orphan", "missing", "same", 1))).then().block();
                mongo.insertAll(List.of(log("1", "a", "old", "same"), log("2", "a", "keep", "same"),
                        log("3", "a", null, "same"), log("4", "a", null, "unique"),
                        log("5", "b", "other", "same"), log("6", "a", "missing", "unknown"))).then().block();
                mongo.insertAll(List.of(rule("single", "a"), rule("shared", "a", "b"), rule("all"))).then().block();

                cleanup.expire("a", new Date(2)).block();
                assertEquals(1, cleanup.countOrphanLogs().block());
                assertEquals(List.of("2", "3", "5", "6"), mongo.findAll(RssDlLog.class)
                        .map(RssDlLog::getLogId).sort().collectList().block());
                assertEquals(List.of("keep", "orphan", "other"), mongo.findAll(RssFeedRecord.class)
                        .map(RssFeedRecord::getRecordId).sort().collectList().block());

                cleanup.removeFeed("a").block();
                cleanup.removeFeed("a").block();
                assertEquals("b", mongo.findAll(RssFeedInfo.class).single().block().getFeedId());
                assertEquals("5", mongo.findAll(RssDlLog.class).single().block().getLogId());
                assertEquals(List.of("orphan", "other"), mongo.findAll(RssFeedRecord.class)
                        .map(RssFeedRecord::getRecordId).sort().collectList().block());
                assertEquals(0, mongo.findById("single", RssRuleInfo.class).block().getStatus());
                assertEquals(List.of("b"), mongo.findById("shared", RssRuleInfo.class).block().getFeedIds());
                assertEquals(1, mongo.findById("all", RssRuleInfo.class).block().getStatus());
            } finally {
                Mono.from(database.drop()).block();
            }
        }
    }

    private RssRuleInfo rule(String id, String... feeds) {
        var rule = new RssRuleInfo();
        rule.setRuleId(id);
        rule.setFeedIds(List.of(feeds));
        return rule;
    }

    private RssFeedRecord record(String id, String feed, String title, long time) {
        var record = new RssFeedRecord();
        record.setRecordId(id);
        record.setFeedId(feed);
        record.setRecordTitle(title);
        record.setRecordPubdate(new Date(time));
        return record;
    }

    private RssDlLog log(String id, String feed, String record, String title) {
        var log = new RssDlLog();
        log.setLogId(id);
        log.setFeedId(feed);
        log.setRecordId(record);
        log.setRecordTitle(title);
        return log;
    }
}
