package com.coolkid.coolkidrss.controller;

import com.coolkid.coolkidrss.entity.RssFeedRecord;
import com.coolkid.coolkidrss.model.request.FeedRecordReq;
import com.coolkid.coolkidrss.model.request.RssFeedInfoPOJO;
import com.coolkid.coolkidrss.model.request.RssFeedSortReq;
import com.coolkid.coolkidrss.model.request.TmdbRefreshReq;
import com.coolkid.coolkidrss.model.response.FailResult;
import com.coolkid.coolkidrss.model.response.Page;
import com.coolkid.coolkidrss.model.response.Result;
import com.coolkid.coolkidrss.model.response.RssFeedInfoList;
import com.coolkid.coolkidrss.model.response.RssPatch;
import com.coolkid.coolkidrss.model.response.SuccessResult;
import com.coolkid.coolkidrss.model.tmdb.TmdbMediaInfo;
import com.coolkid.coolkidrss.service.FeedService;
import com.coolkid.coolkidrss.service.RssFeedRecordService;
import lombok.Data;
import com.coolkid.coolkidrss.service.impl.UnreadStream;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpResponse;
import reactor.core.publisher.Flux;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.Comparator;
import java.util.List;

@Data
@RestController
@RequestMapping("/api/feed")
public class FeedController {
    private final FeedService feedService;
    private final RssFeedRecordService rssFeedRecordService;
    private final UnreadStream unreadStream;

    @GetMapping(value = "unread", produces = "text/event-stream")
    public Flux<ServerSentEvent<Map<String, Integer>>> unread(ServerHttpResponse response) {
        response.getHeaders().set("X-Accel-Buffering", "no");
        response.getHeaders().setCacheControl("no-cache");
        return unreadStream.snapshots().map(counts -> ServerSentEvent.builder(counts).build());
    }

    @GetMapping("getFeedList")
    public Mono<Result<List<RssFeedInfoList>>> getFeedList(
            boolean full, @RequestParam(defaultValue = "true") boolean includeUnread) {
        return (includeUnread ? feedService.getRessFeedInfoList(full) : feedService.get(full).map(RssFeedInfoList::new))
                .sort(Comparator.comparingInt(RssFeedInfoList::getSortOn))
                .collectList()
                .map(SuccessResult::new);
    }

    @PostMapping("getFeedRecord")
    public  Mono<Result<Page<RssFeedRecord>>> getFeedRecord(@RequestBody FeedRecordReq feedRecordReq){
        return feedService.getRecord(feedRecordReq).map(SuccessResult::new);
    }

    @GetMapping("recordPatch")
    public Mono<Result<RssPatch>> recordPatch(String recordId) {
        return rssFeedRecordService.getPatch(recordId)
                .switchIfEmpty(Mono.error(new IllegalArgumentException("record_id非法")))
                .map(SuccessResult::new);
    }

    @PostMapping("refreshTmdb")
    public Mono<Result<TmdbMediaInfo>> refreshTmdb(@RequestBody TmdbRefreshReq request) {
        if (request == null) {
            return Mono.just(tmdbFailure("请求参数不能为空"));
        }
        return rssFeedRecordService.refreshTmdb(request.getRecordId(), request.getName())
                .map(mediaInfo -> {
                    Result<TmdbMediaInfo> result = new SuccessResult<>();
                    result.setData(mediaInfo);
                    return result;
                })
                .switchIfEmpty(Mono.fromSupplier(() -> tmdbFailure("未找到匹配的 TMDB 数据")));
    }

    private Result<TmdbMediaInfo> tmdbFailure(String message) {
        FailResult<TmdbMediaInfo> result = new FailResult<>();
        result.setCode(404);
        result.setMessage(message);
        return result;
    }

    @GetMapping("readRecord")
    public Mono<Result<String>> readRecord(String recordId){

        return feedService.readRecord(recordId).then(Mono.fromCallable(SuccessResult::new));
    }

    @GetMapping("favRecord")
    public Mono<Result<String>> facRecord(String recordId, Integer fav){
        if(fav != 0 && fav !=1 ){
            return Mono.fromCallable(FailResult::new);
        }

        return feedService.favRecord(recordId, fav).then(Mono.fromCallable(SuccessResult::new));
    }

    @PostMapping("markAllFeedsRead")
    public Mono<Result<String>> markAllFeedsRead() {
        return feedService.markAllFeedsRead().then(Mono.fromCallable(SuccessResult::new));
    }

    @GetMapping("allRead")
    public Mono<Result<String>> allRead(String feedId){
        return feedService.allRead(feedId).then(Mono.fromCallable(SuccessResult::new));
    }

    @GetMapping("delete")
    public Mono<Result<String>> delete(String feedId){
        return feedService.remove(feedId).then(Mono.fromCallable(SuccessResult::new));
    }

    @PostMapping("sorton")
    public Mono<Result<String>> sortOn(@RequestBody RssFeedSortReq rssFeedSortReq) {
        return feedService.sortOn(rssFeedSortReq).then(Mono.fromCallable(SuccessResult::new));
    }

    @PostMapping("save")
    public Mono<Result<String>> save(@RequestBody RssFeedInfoPOJO rssFeedInfo) {
        return feedService.save(rssFeedInfo.toParent()).then(Mono.fromCallable(SuccessResult::new));
    }

    @PostMapping("flush")
    public Mono<Result<String>> flush(@RequestBody RssFeedInfoPOJO rssFeedInfo) {
        return feedService.flush(rssFeedInfo.toParent()).then(Mono.fromCallable(SuccessResult::new));
    }
}
