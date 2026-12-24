package com.vibeteaching.parsing.mq;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = {"app.upload.enabled", "app.parse.enabled"}, havingValue = "true")
public class ParseScheduledTasks {
    private final ScheduledTasks tasks;

    public ParseScheduledTasks(ScheduledTasks tasks) {
        this.tasks = tasks;
    }

    @Scheduled(fixedDelayString = "${app.parse.dispatch-delay-ms:2000}")
    public void dispatch() {
        tasks.dispatch();
    }

    @Scheduled(fixedDelayString = "${app.parse.recovery-delay-ms:15000}")
    public void recover() {
        tasks.recover();
    }

    @Scheduled(initialDelayString = "${app.parse.mq-initial-delay-ms:3000}", fixedDelayString = "${app.parse.mq-check-delay-ms:15000}")
    public void connectConsumer() {
        tasks.connectConsumer();
    }
}
