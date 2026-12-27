package com.coolkid.coolkidrss.task.impl;

import com.coolkid.coolkidrss.dao.RssFeedInfoRepository;
import com.coolkid.coolkidrss.service.FeedRecordService;
import com.coolkid.coolkidrss.service.RssUpdateScheduleService;
import com.coolkid.coolkidrss.task.ScheduledTask;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Slf4j
@Data
public class RssUpdateQueueJob implements ScheduledTask {
    private final RssFeedInfoRepository rssFeedInfoRepository;
    private final FeedRecordService feedRecordService;
    private final RssUpdateScheduleService rssUpdateScheduleService;
    private final AtomicBoolean reconciliationRunning = new AtomicBoolean();
    private volatile Instant lastClaim = Instant.EPOCH;

    public boolean isPollingHealthy() {
        return devMode || lastClaim.isAfter(Instant.now().minusSeconds(30));
    }
    private static final String TASK_NAME = "RssUpdateQueueJob";

    @Value("${coolkidrss.devmode}")
    private boolean devMode;

    // Scan MongoDB at startup and periodically without blocking the scheduler
    // thread on Redis/MongoDB I/O or overlapping reconciliation runs.
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    public void reconcileJob() {
        if (!devMode && reconciliationRunning.compareAndSet(false, true)) {
            reconcileSchedule().doFinally(signal -> reconciliationRunning.set(false)).subscribe();
        }
    }

    Mono<Void> reconcileSchedule() {
        return Mono.defer(() -> devMode ? Mono.empty() : rssUpdateScheduleService.restore())
                .timeout(Duration.ofMinutes(2))
                .onErrorResume(error -> {
                    log.error("恢复 RSS 更新调度失败，下次定时检查将重试", error);
                    return Mono.empty();
                });
    }

    @Override
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.SECONDS)
    public void mainJob() {
        if (devMode) {
            return;
        }
        runDue(Instant.now())
                .subscribe(ignored -> { }, error -> log.error("领取 RSS 更新任务失败", error));
    }

    Mono<Void> runDue(Instant now) {
        return Flux.defer(() -> rssUpdateScheduleService.claimDue(now, 32))
                .doOnComplete(() -> lastClaim = Instant.now())
                .flatMap(feedId -> updateFeed(feedId, now), 32)
                .then();
    }

    private Mono<Void> updateFeed(String feedId, Instant now) {
        return Mono.defer(() -> rssFeedInfoRepository.findById(feedId))
                .filter(feed -> Integer.valueOf(1).equals(feed.getStatus()))
                // Materialize the empty result before working with a Mono<Void>.
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(result -> {
                    if (result.isEmpty()) {
                        return rssUpdateScheduleService.cancel(feedId);
                    }
                    var feed = result.get();
                    if (feed.getFeedNextUpdate() != null && feed.getFeedNextUpdate().toInstant().isAfter(now)) {
                        // Redis and MongoDB may temporarily disagree; never discard an active feed.
                        return rssUpdateScheduleService.schedule(feedId, feed.getFeedNextUpdate().toInstant());
                    }
                    log.info("开始更新 rss name:{}", feed.getFeedName());
                    return feedRecordService.save(feed);
                })
                // Finish before the five-minute claim lease expires.
                .timeout(Duration.ofMinutes(4))
                .onErrorResume(error -> {
                    log.error("更新 RSS 失败，稍后重试，feedId:{}", feedId, error);
                    return Mono.defer(() -> rssUpdateScheduleService.schedule(feedId, Instant.now().plus(Duration.ofMinutes(1))))
                            .onErrorResume(retryError -> {
                                // The original entry remains leased. Other feeds must keep running.
                                log.error("重新调度 RSS 失败，租约到期后将重新领取，feedId:{}", feedId, retryError);
                                return Mono.empty();
                            });
                })
                .then();
    }

    @Override
    public String taskName() {
        return TASK_NAME;
    }
}
