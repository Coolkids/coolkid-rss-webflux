package com.coolkid.coolkidrss.service.impl;

import cn.hutool.core.date.DateUtil;
import com.coolkid.coolkidrss.dao.RssFeedInfoRepository;
import com.coolkid.coolkidrss.entity.RssFeedInfo;
import com.coolkid.coolkidrss.entity.RssFeedRecord;
import com.coolkid.coolkidrss.service.DownloadService;
import com.coolkid.coolkidrss.service.FeedEnrichmentService;
import com.coolkid.coolkidrss.service.FeedRecordService;
import com.coolkid.coolkidrss.service.RssFeedRecordService;
import com.coolkid.coolkidrss.service.RssUpdateScheduleService;
import com.coolkid.coolkidrss.util.FeedUtil;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.time.DateUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Date;


@Slf4j
@Data
@Service
public class FeedRecordServiceImpl implements FeedRecordService {
    private final RssFeedRecordService rssFeedRecordService;
    private final RssFeedInfoRepository rssFeedInfoRepository;
    private final FeedCleanupService cleanup;
    private final UnreadStream unreadStream;
    private final FeedUtil feedUtil;
    private final RssUpdateScheduleService rssUpdateScheduleService;
    private final FeedEnrichmentService feedEnrichmentService;
    private final DownloadService downloadService;

    @Value("${coolkidrss.devmode}")
    private boolean devMode;

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Mono<Void> save(RssFeedInfo rssFeedInfo) {
        Date now = new Date();
        Integer months = rssFeedInfo.getRetentionMonths();
        Date cutoff = months == null || months <= 0 ? null : DateUtils.addMonths(now, -months);
        Date nextUpdate = DateUtils.addMinutes(now, rssFeedInfo.getFeedCrontab());
        return Mono.fromCallable(() -> feedUtil.getItems(rssFeedInfo.getFeedUrl(), rssFeedInfo.getFeedId(), rssFeedInfo.getFeedType()))
                .subscribeOn(Schedulers.boundedElastic())
                .map(items -> cutoff == null ? items : items.stream()
                        .filter(item -> !item.getRecordPubdate().before(cutoff)).toList())
                .flatMap(items -> CollectionUtils.isEmpty(items)
                        ? Mono.just(java.util.List.<RssFeedRecord>of())
                        : rssFeedRecordService.saveOrUpdateAndReturnNew(items).collectList())
                .doOnNext(items -> feedEnrichmentService.submit(items, rssFeedInfo.getFeedType()))
                .then(rssFeedInfoRepository.updateDateById(
                        rssFeedInfo.getFeedId(),
                        now,
                        nextUpdate,
                        now
                ))
                .flatMap(updated -> updated > 0 ? Mono.just(true)
                        : rssFeedInfoRepository.existsById(rssFeedInfo.getFeedId()))
                .flatMap(exists -> {
                    if (!exists) {
                        // 拉取期间订阅已删除，清理迟到的写入，不再调度或下载。
                        return cleanup.removeRecords(rssFeedInfo.getFeedId());
                    }
                    return finishUpdate(rssFeedInfo, cutoff, nextUpdate);
                });
    }

    private Mono<Void> finishUpdate(RssFeedInfo rssFeedInfo, Date cutoff, Date nextUpdate) {
        return (cutoff == null ? Mono.<Void>empty() : cleanup.expire(rssFeedInfo.getFeedId(), cutoff))
                .doOnSuccess(ignored -> unreadStream.refresh())
                .then(rssUpdateScheduleService.schedule(rssFeedInfo.getFeedId(), nextUpdate.toInstant()))
                .doOnSuccess(ignored -> log.info("更新完毕：{}, 时间：{}", rssFeedInfo.getFeedUrl(),
                        DateUtil.format(new Date(), "yyyy-MM-dd HH:mm:ss")))
                .doOnSuccess(ignored -> triggerDownload(rssFeedInfo.getFeedId()))
                .then();
    }

    private void triggerDownload(String feedId) {
        if (devMode) {
            return;
        }
        // 下载器的同步调用不占用 Feed 更新任务的租约时间。
        Mono.defer(() -> downloadService.downloadForFeed(feedId))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(ignored -> { }, error -> log.error("自动下载失败，feedId:{}", feedId, error));
    }
}
