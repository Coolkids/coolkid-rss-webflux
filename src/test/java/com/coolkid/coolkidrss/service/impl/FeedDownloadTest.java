package com.coolkid.coolkidrss.service.impl;

import com.coolkid.coolkidrss.dao.*;
import com.coolkid.coolkidrss.entity.*;
import com.coolkid.coolkidrss.service.*;
import com.coolkid.coolkidrss.util.FeedUtil;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FeedDownloadTest {
    @Test
    void emptyRefreshStillTriggersDownloadOnlyOnSuccess() {
        var feeds = mock(RssFeedInfoRepository.class);
        var schedule = mock(RssUpdateScheduleService.class);
        var downloads = mock(DownloadService.class);
        var util = mock(FeedUtil.class);
        var service = new FeedRecordServiceImpl(mock(RssFeedRecordService.class), feeds,
                mock(RssFeedRecordRepository.class), mock(UnreadStream.class), util, schedule,
                mock(FeedEnrichmentService.class), downloads);
        var feed = new RssFeedInfo();
        feed.setFeedId("a");
        when(util.getItems(any(), eq("a"), any())).thenReturn(List.of());
        when(feeds.updateDateById(eq("a"), any(), any(), any())).thenReturn(Mono.just(1L));
        when(schedule.schedule(eq("a"), any())).thenReturn(Mono.error(new IllegalStateException()), Mono.empty());
        when(downloads.downloadForFeed("a")).thenReturn(Mono.empty());

        assertThrows(IllegalStateException.class, () -> service.save(feed).block());
        verifyNoInteractions(downloads);
        service.save(feed).block();
        verify(downloads, timeout(2000)).downloadForFeed("a");
    }

    @Test
    void globalAndSharedRulesSearchOnlyCurrentFeedWithoutDateLimit() {
        var mongo = mock(ReactiveMongoTemplate.class);
        var rules = mock(RssRuleInfoRepository.class);
        var clients = mock(RssDlInfoRepository.class);
        var service = new DownloadServiceImpl(List.of(), rules, new RssFeedRecordService(mongo, null), clients);
        var global = rule(List.of());
        var shared = rule(List.of("a", "b"));
        when(rules.findByStatus(1)).thenReturn(Flux.just(global, shared, rule(List.of("b"))));
        when(clients.findById("client")).thenReturn(Mono.just(new RssDlInfo()));
        when(mongo.find(any(Query.class), eq(RssFeedRecord.class))).thenReturn(Flux.empty());

        service.downloadForFeed("a").block();

        var queries = ArgumentCaptor.forClass(Query.class);
        verify(mongo, times(2)).find(queries.capture(), eq(RssFeedRecord.class));
        for (Query query : queries.getAllValues()) {
            var criteria = query.getQueryObject();
            assertEquals("a", criteria.get("feed_id"));
            assertFalse(criteria.toString().contains("record_pubdate"));
            assertTrue(criteria.toString().contains("record_isdl=0"));
            assertFalse(query.isLimited());
        }
    }

    private RssRuleInfo rule(List<String> feeds) {
        var rule = new RssRuleInfo();
        rule.setFeedIds(feeds);
        rule.setDlId("client");
        rule.setRuleType(1);
        rule.setRuleParam(".*");
        return rule;
    }
}
