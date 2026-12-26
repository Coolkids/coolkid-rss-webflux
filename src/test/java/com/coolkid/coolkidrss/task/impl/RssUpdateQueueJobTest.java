package com.coolkid.coolkidrss.task.impl;

import com.coolkid.coolkidrss.dao.RssFeedInfoRepository;
import com.coolkid.coolkidrss.entity.RssFeedInfo;
import com.coolkid.coolkidrss.service.FeedRecordService;
import com.coolkid.coolkidrss.service.RssUpdateScheduleService;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RssUpdateQueueJobTest {
    private final RssFeedInfoRepository repository = mock(RssFeedInfoRepository.class);
    private final FeedRecordService records = mock(FeedRecordService.class);
    private final RssUpdateScheduleService schedule = mock(RssUpdateScheduleService.class);
    private final RssUpdateQueueJob job = new RssUpdateQueueJob(repository, records, schedule);
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private RssFeedInfo feed(String id) {
        RssFeedInfo feed = new RssFeedInfo();
        feed.setFeedId(id);
        feed.setFeedName(id);
        return feed;
    }

    @Test
    void redisRetryFailureDoesNotCancelOtherClaimsAndLaterClaimSucceeds() {
        RssFeedInfo first = feed("a"), second = feed("b");
        when(schedule.claimDue(any(), eq(32))).thenReturn(Flux.just("a", "b"), Flux.just("a"));
        when(repository.findById("a")).thenReturn(Mono.just(first));
        when(repository.findById("b")).thenReturn(Mono.just(second));
        when(records.save(first)).thenReturn(Mono.error(new IllegalStateException("Redis unavailable")), Mono.empty());
        when(records.save(second)).thenReturn(Mono.empty());
        when(schedule.schedule(eq("a"), any(Instant.class))).thenReturn(Mono.error(new IllegalStateException("Redis unavailable")));

        StepVerifier.create(job.runDue(NOW)).verifyComplete();
        verify(records).save(second);
        StepVerifier.create(job.runDue(NOW.plusSeconds(300))).verifyComplete();
        verify(records, times(2)).save(first);
    }

    @Test
    void futureTimestampRequeuesRatherThanLosingTaskAndDeletedFeedIsRemoved() {
        RssFeedInfo future = feed("future");
        Instant next = NOW.plusSeconds(120);
        future.setFeedNextUpdate(Date.from(next));
        when(schedule.claimDue(NOW, 32)).thenReturn(Flux.just("future", "deleted"));
        when(repository.findById("future")).thenReturn(Mono.just(future));
        when(repository.findById("deleted")).thenReturn(Mono.empty());
        when(schedule.schedule("future", next)).thenReturn(Mono.empty());
        when(schedule.cancel("deleted")).thenReturn(Mono.empty());
        StepVerifier.create(job.runDue(NOW)).verifyComplete();
        verify(schedule).schedule("future", next);
        verify(schedule).cancel("deleted");
        verifyNoInteractions(records);
    }

    @Test
    void hungRefreshTimesOutBeforeClaimLeaseExpires() {
        RssFeedInfo first = feed("a"), second = feed("b");
        when(schedule.claimDue(NOW, 32)).thenReturn(Flux.just("a", "b"));
        when(repository.findById("a")).thenReturn(Mono.just(first));
        when(repository.findById("b")).thenReturn(Mono.just(second));
        when(records.save(first)).thenReturn(Mono.never());
        when(records.save(second)).thenReturn(Mono.empty());
        when(schedule.schedule(eq("a"), any(Instant.class))).thenReturn(Mono.empty());

        StepVerifier.withVirtualTime(() -> job.runDue(NOW))
                .thenAwait(Duration.ofMinutes(4))
                .verifyComplete();
        verify(records).save(second);
        verify(schedule).schedule(eq("a"), any(Instant.class));
    }

    @Test
    void reconciliationRetriesOnNextSubscriptionEvenAfterStartupFailure() {
        when(schedule.restore()).thenReturn(Mono.error(new IllegalStateException("Redis unavailable")), Mono.empty());
        Mono<Void> recurring = job.reconcileSchedule();
        StepVerifier.create(recurring).verifyComplete();
        StepVerifier.create(recurring).verifyComplete();
        verify(schedule, times(2)).restore();
    }
}
