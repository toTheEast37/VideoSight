package com.vibeteaching.qa;

import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

@Component
public class AgentTraceFilter extends OncePerRequestFilter {
    private static final Pattern AGENT_PATH = Pattern.compile("/api/(?:videos/[^/]+/ask/agent|qa/general-explanation)");
    private final DefaultIdentifierGenerator ids;
    private final boolean includeText;

    public AgentTraceFilter(@Value("${app.qa.trace.worker-id:0}") long workerId,
                            @Value("${app.qa.trace.datacenter-id:0}") long datacenterId,
                            @Value("${app.qa.trace.include-text:false}") boolean includeText) {
        ids = new DefaultIdentifierGenerator(workerId, datacenterId);
        this.includeText = includeText;
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !AGENT_PATH.matcher(
                UrlPathHelper.defaultInstance.getPathWithinApplication(request)).matches();
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                              FilterChain chain) throws ServletException, IOException {
        String id;
        try {
            id = ids.nextId(null).toString();
        } catch (RuntimeException ex) {
            // 例如主机时钟回拨；追踪降级时仍允许用户完成提问。
            id = "fallback-" + UUID.randomUUID();
            LoggerFactory.getLogger(AgentTraceFilter.class).warn("雪花 ID 生成失败，本次问答使用备用 ID {}", id);
        }
        response.setHeader("X-Trace-Id", id);
        try (AgentTrace trace = new AgentTrace(id, includeText)) {
            try {
                chain.doFilter(request, response);
            } catch (ServletException | IOException | RuntimeException ex) {
                trace.finishRequest(Math.max(500, response.getStatus()));
                throw ex;
            }
            trace.finishRequest(response.getStatus());
        }
    }
}
