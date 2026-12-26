package com.coolkid.coolkidrss.service;

import com.coolkid.coolkidrss.dao.RssFeedInfoRepository;
import com.coolkid.coolkidrss.entity.RssFeedInfo;
import com.coolkid.coolkidrss.util.RedisUtil;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.Date;

import static org.mockito.Mockito.*;

class RssUpdateScheduleServiceTest {
    @Test
    void reconciliationUsesInsertIfAbsentAndDoesNotCancelHealthyFeedsOnError() {
        RssFeedInfoRepository repository = mock(RssFeedInfoRepository.class);
        RedisUtil<?> redis = mock(RedisUtil.class);
        RssUpdateScheduleService scheduler = new RssUpdateScheduleService(repository, redis);
        Instant next = Instant.parse("2026-01-01T00:00:00Z");
        RssFeedInfo first = new RssFeedInfo();
        first.setFeedId("a");
        first.setFeedNextUpdate(Date.from(next));
        RssFeedInfo second = new RssFeedInfo();
        second.setFeedId("b");
        second.setFeedNextUpdate(Date.from(next));
        when(repository.findByStatus(1)).thenReturn(Flux.just(first, second));
        when(redis.scheduleIfAbsent(RssUpdateScheduleService.SCHEDULE_KEY, "a", next))
                .thenReturn(Mono.error(new IllegalStateException("Redis unavailable")));
        when(redis.scheduleIfAbsent(RssUpdateScheduleService.SCHEDULE_KEY, "b", next)).thenReturn(Mono.empty());

        StepVerifier.create(scheduler.restore()).expectError(IllegalStateException.class).verify();
        verify(redis).scheduleIfAbsent(RssUpdateScheduleService.SCHEDULE_KEY, "a", next);
        verify(redis).scheduleIfAbsent(RssUpdateScheduleService.SCHEDULE_KEY, "b", next);
        verifyNoMoreInteractions(redis);
    }
}
