CREATE TABLE video_part_summary (
    task_id VARCHAR(36) NOT NULL,
    content_key CHAR(64) NOT NULL COMMENT '提炼版本、模型与分段输入的摘要',
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    summary_json LONGTEXT NOT NULL COMMENT '已通过校验的分段摘要及原文引用',
    PRIMARY KEY (task_id, content_key),
    CONSTRAINT fk_part_summary_task FOREIGN KEY (task_id) REFERENCES parse_task (task_id),
    CONSTRAINT ck_part_summary_range CHECK (start_ms >= 0 AND end_ms > start_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
