package com.vibeteaching.qa;

import com.vibeteaching.qa.persistence.PartSummaryMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Repository;

@Repository
@DependsOn("uploadFlyway")
@ConditionalOnProperty(name = {"app.upload.enabled", "app.qa.enabled"}, havingValue = "true")
class PartStore {
    private final PartSummaryMapper mapper;

    PartStore(PartSummaryMapper mapper) {
        this.mapper = mapper;
    }

    String find(long assetId, String taskId, String contentKey) {
        return mapper.find(assetId, taskId, contentKey);
    }

    void save(long assetId, String taskId, String contentKey, long startMs, long endMs, String payload) {
        mapper.save(assetId, taskId, contentKey, startMs, endMs, payload);
    }
}
