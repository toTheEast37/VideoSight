package com.vibeteaching.qa.persistence;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PartSummaryMapper {
    @Select("""
            SELECT p.summary_json FROM video_part_summary p
            JOIN parse_task t ON t.task_id = p.task_id
            WHERE t.asset_id = #{assetId} AND p.task_id = #{taskId} AND p.content_key = #{key}
            """)
    String find(@Param("assetId") long assetId, @Param("taskId") String taskId, @Param("key") String key);

    // 用同一条语句检查资产归属。不存在或不匹配时子查询返回 NULL，主键拒绝写入。
    @Insert("""
            INSERT INTO video_part_summary (task_id, content_key, start_ms, end_ms, summary_json)
            VALUES ((SELECT task_id FROM parse_task WHERE asset_id = #{assetId} AND task_id = #{taskId}),
                    #{key}, #{startMs}, #{endMs}, #{payload})
            ON DUPLICATE KEY UPDATE start_ms = #{startMs}, end_ms = #{endMs}, summary_json = #{payload}
            """)
    void save(@Param("assetId") long assetId, @Param("taskId") String taskId, @Param("key") String key,
              @Param("startMs") long startMs, @Param("endMs") long endMs, @Param("payload") String payload);
}
