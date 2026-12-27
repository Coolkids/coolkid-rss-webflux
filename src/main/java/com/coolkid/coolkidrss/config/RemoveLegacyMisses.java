package com.coolkid.coolkidrss.config;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class RemoveLegacyMisses implements ApplicationRunner {
    private final ReactiveMongoTemplate mongo;

    @Override
    public void run(ApplicationArguments args) {
        String collection = "anitopy_tmdb_miss";
        mongo.collectionExists(collection)
                .filter(Boolean::booleanValue)
                .flatMap(exists -> mongo.dropCollection(collection))
                .block();
    }
}
