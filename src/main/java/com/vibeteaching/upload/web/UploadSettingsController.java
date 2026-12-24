package com.vibeteaching.upload.web;

import com.vibeteaching.parsing.config.ParseProperties;
import com.vibeteaching.upload.UploadService;
import com.vibeteaching.upload.config.UploadProperties;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class UploadSettingsController {
    private final UploadProperties properties;
    private final ParseProperties parsing;

    public UploadSettingsController(UploadProperties properties, ParseProperties parsing) {
        this.properties = properties;
        this.parsing = parsing;
    }

    @GetMapping("/api/upload-settings")
    public Map<String, Object> settings() {
        return Map.of("enabled", properties.enabled(), "chunkSize", properties.chunkSize(),
                "maxParseInputBytes", parsing.maxInputBytes(),
                "maxParseDurationSeconds", Math.min(parsing.maxDuration().toSeconds(),
                        (long) parsing.maxFrames() * parsing.frameIntervalSeconds()),
                "maxFileSize", properties.maxFileSize(), "maxRounds", properties.maxRounds(),
                "concurrency", properties.concurrency(), "requestTimeoutMs", properties.requestTimeoutMs(),
                "retryDelayMs", properties.retryDelayMs(), "fingerprintAlgorithm", UploadService.FINGERPRINT_ALGORITHM);
    }
}
