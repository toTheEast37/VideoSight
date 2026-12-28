import { formatSourceTime } from './parse-core.mjs';

const nodeLabels = {
  'request': '问答请求', 'prepare': '检索准备', 'planner': '问题规划',
  'model.plan': '问题规划', 'model.embedding': '向量化',
  'retrieve': '混合检索', 'executor': '生成回答', 'model.answer': '生成回答',
  'critic': '证据审查', 'model.review': '证据审查', 'rerank': '重排',
  'model.rerank': '重排', 'validateDraft': '草稿校验', 'validateReview': '终审校验',
  'partPreparation': '准备分段摘要', 'model.part': '提炼分段摘要',
  'summary': '生成总结', 'model.summary': '生成总结',
  'summaryReview': '审查总结', 'model.summary_review': '审查总结',
  'chat': '基础交流', 'model.chat': '基础交流',
  'firstRound': '首轮问答', 'supplement': '补证'
};
const statusLabels = { ANSWERED: '已回答', PARTIAL: '部分回答', INSUFFICIENT_EVIDENCE: '证据不足', FAILED: '执行失败' };
const errorLabels = {
  QA_MODEL_TIMEOUT: '调用超时', QA_MODEL_UNAVAILABLE: '模型服务不可用',
  QA_INVALID_MODEL_RESPONSE: '模型输出校验失败', QA_DATABASE_UNAVAILABLE: '数据库不可用',
  QA_RERANK_NOT_CONFIGURED: '重排模型未配置', INVALID_QA_REQUEST: '请求格式不正确'
};
const validationLabels = {
  INVALID_REVIEW_CHECKS: '审查要点与结论或上轮缺口不匹配',
  PART_QUOTE_NOT_IN_SOURCE: '分段要点的证据编号或引文无效',
  UNKNOWN_SOURCE_ID: '引用 ID 不在候选证据中', QUOTE_NOT_IN_SOURCE: '引文并非原文子串',
  INVALID_OBJECT: '输出对象格式错误', INVALID_STATUS: '回答状态无效',
  ITEMS_STATUS_MISMATCH: '回答状态与内容不匹配', INVALID_CITATION_COUNT: '引用数量无效',
  INVALID_TEXT: '文本格式或长度无效', CALL_TIMEOUT: '整个 HTTP 调用超时', SOCKET_TIMEOUT: '网络读写或连接超时'
};
const nodeName = node => nodeLabels[node] || node;
const statusName = status => statusLabels[status] || '未完成';
const duration = ms => ms >= 1000 ? (ms / 1000).toFixed(2) + ' 秒' : ms + ' 毫秒';
const number = n => Number(n).toLocaleString('zh-CN');

function element(tag, className, content) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (content !== undefined) node.textContent = content;
  return node;
}

function heading(text) {
  return element('h4', 'qa-diagnostic-heading', text);
}

function metric(label, value, help) {
  const card = element('div', 'qa-metric');
  card.append(element('span', 'qa-metric-label', label), element('strong', '', value));
  if (help) card.append(element('small', '', help));
  return card;
}

function questionLabel(index, questions, subquestions) {
  const question = questions.find(q => q.index === index)?.question || subquestions[index - 1]?.question;
  return typeof question === 'string' && question.trim() ? question : '子问题 ' + index;
}

function scope(item, questions, subquestions) {
  return item.subquestionIndex == null ? '' : ' · 「' + questionLabel(item.subquestionIndex, questions, subquestions)
    + '」' + (item.round == null ? '' : ' / 第 ' + item.round + ' 轮');
}

function traceFooter(traceId) {
  const footer = element('div', 'qa-trace-footer');
  const code = element('code', '', traceId);
  footer.append(element('span', '', 'Trace ID'), code);
  if (navigator.clipboard?.writeText) {
    const copy = element('button', 'text-button qa-copy-trace', '复制');
    copy.type = 'button';
    copy.addEventListener('click', async () => {
      try {
        await navigator.clipboard.writeText(traceId);
        copy.textContent = '已复制';
      } catch {
        copy.textContent = '请手动复制';
      }
    });
    footer.append(copy);
  }
  return footer;
}

export function renderQaDiagnostics(diagnostics, responseTraceId, subquestions = []) {
  const d = diagnostics;
  if (!d || typeof d.processingMs !== 'number' || !Array.isArray(d.subquestions)
      || !Array.isArray(d.modelTimings) || !Array.isArray(d.failures)) {
    return responseTraceId ? traceFooter(responseTraceId) : null;
  }
  const section = element('details', 'qa-diagnostics');
  const questions = d.subquestions;
  const supplements = questions.filter(q => q.supplement === 'COMPLETED' || q.supplement === 'FAILED');
  const recovered = questions.filter(q => q.supplement === 'COMPLETED'
      && q.firstStatus !== 'ANSWERED' && q.finalStatus === 'ANSWERED').length;
  const firstFallback = questions.some(q => q.firstRerankFallback);
  const failed = d.failures.length > 0 || firstFallback || questions.some(q => q.supplement === 'FAILED');

  const summary = element('summary', 'qa-diagnostic-summary');
  const title = element('span', 'qa-diagnostic-title', '本次问答诊断');
  const stats = element('span', 'qa-diagnostic-meta',
      duration(d.processingMs) + ' · ' + d.modelCallCount + ' 次模型调用 · ' + supplements.length + ' 项补证');
  const firstFailure = d.failures[0];
  const alert = firstFailure ? nodeName(firstFailure.node) + ' · ' + (errorLabels[firstFailure.errorCode] || firstFailure.errorCode)
      : firstFallback ? '首轮重排失败' : '补证失败';
  summary.append(title, stats, element('span', failed ? 'qa-diagnostic-alert' : 'qa-diagnostic-chevron',
      failed ? alert : '展开详情'));
  section.open = failed;
  section.append(summary);

  const body = element('div', 'qa-diagnostic-body');
  const metrics = element('div', 'qa-metrics');
  metrics.append(metric('后端处理耗时', duration(d.processingMs), '问答进入后端至摘要生成'),
      metric('模型调用', number(d.modelCallCount) + ' 次', '累计 ' + duration(d.modelDurationMs)),
      metric('已报告 Token', d.reportedTokens == null ? '未知' : number(d.reportedTokens),
          d.usageReportedCalls + ' / ' + d.modelCallCount + ' 次调用报告完整用量'),
      metric('补证找回', recovered + ' / ' + supplements.length, '补证后达到已回答的子问题'));
  body.append(metrics);

  if (d.noEvidence) body.append(element('p', 'qa-diagnostic-note', '当前视频没有可用的文字窗口，视频相关任务缺少证据。'));
  else if (d.windowCount != null) {
    let note = '可用窗口 ' + d.windowCount + ' 个';
    if (d.cacheHits != null) note += ' · 向量缓存命中 ' + d.cacheHits + ' / ' + (d.cacheHits + d.cacheMisses) + ' 个不同内容';
    body.append(element('p', 'qa-diagnostic-note', note));
  }

  if (d.failures.length) {
    const warning = element('div', 'qa-failure-box');
    warning.append(heading('异常与降级'));
    for (const failure of d.failures) {
      const title = nodeName(failure.node) + '：' + (errorLabels[failure.errorCode] || failure.errorCode) + scope(failure, questions, subquestions);
      warning.append(element('p', 'qa-failure-title', title),
          element('small', '', failure.errorCode + (failure.reason ? ' · ' + (validationLabels[failure.reason] || failure.reason) : '')));
    }
    body.append(warning);
  }

  if (d.modelTimings.length) {
    const timing = element('section', 'qa-diagnostic-section');
    timing.append(heading('模型耗时'));
    const max = Math.max(1, ...d.modelTimings.map(row => row.durationMs));
    for (const row of [...d.modelTimings].sort((a, b) => b.durationMs - a.durationMs)) {
      const item = element('div', 'qa-timing-row');
      const bar = element('div', 'qa-timing-track');
      const fill = element('span', 'qa-timing-fill');
      fill.style.width = (100 * row.durationMs / max) + '%';
      bar.append(fill);
      item.append(element('span', 'qa-timing-label', nodeName(row.node) + ' · ' + row.calls + ' 次'),
          bar, element('span', 'qa-timing-value', duration(row.durationMs)));
      timing.append(item);
    }
    if (d.slowestCall) {
      const slow = d.slowestCall;
      timing.append(element('p', 'qa-diagnostic-note',
          '最慢单次：' + nodeName(slow.node) + ' · ' + duration(slow.durationMs) + scope(slow, questions, subquestions)
          + ' · ' + slow.model));
    }
    body.append(timing);
  }

  if (questions.length) {
    const evidence = element('section', 'qa-diagnostic-section');
    evidence.append(heading('分项处理结果'));
    let showRankingHelp = false;
    for (const q of questions) {
      const task = subquestions[q.index - 1];
      const row = element('div', 'qa-diagnostic-question');
      const trail = element('div', 'qa-status-path');
      const finalLabel = q.supplement === 'FAILED' ? '补证失败 · 保留首轮'
          : q.supplement === 'COMPLETED' ? '补查后' + statusName(q.finalStatus)
            : statusName(q.finalStatus);
      row.append(element('p', 'qa-diagnostic-question-text', questionLabel(q.index, questions, subquestions)));
      if (q.firstStatus) trail.append(element('span', 'qa-path-step', '首轮' + statusName(q.firstStatus)));
      if (q.supplement === 'COMPLETED' || q.supplement === 'FAILED') trail.append(element('span', 'qa-path-arrow', '→'),
          element('span', 'qa-path-step', '补证'));
      const final = element('span', 'qa-path-step qa-path-final', finalLabel);
      final.dataset.tone = q.supplement === 'FAILED' ? 'warning' : q.finalStatus === 'ANSWERED' ? 'success' : 'warning';
      trail.append(final);
      row.append(trail);

      if (task?.type === 'CHAT' || task?.type === 'VIDEO_SUMMARY') {
        const note = task.type === 'CHAT' ? '基础交流无需检索视频。'
            : task.items.length ? '分段总结的来源见上方各要点引用。' : '本次总结没有可引用的要点。';
        row.append(element('p', 'qa-diagnostic-note', note));
        evidence.append(row);
        continue;
      }
      if (q.firstRerankFallback) {
        row.append(element('p', 'qa-failure-title', '首轮重排失败，已改用加权前三。'));
      } else if (q.firstRerankCompleted && !q.evidence.length) {
        row.append(element('p', 'qa-diagnostic-note', '首轮重排已完成。'));
      }
      if (q.evidence.length) showRankingHelp = true;
      for (const source of q.evidence) {
        const line = element('div', 'qa-rank-row');
        const identity = element('div', 'qa-rank-source');
        identity.append(element('strong', '', formatSourceTime(source.startMs)),
            element('small', '', source.citationIds.join(' / ')));
        const selection = source.firstSelected ? ' · 已入选' : ' · 未入选';
        const first = source.firstRank == null ? '未进前十' : '#' + source.firstRank + (q.firstRerankCompleted ? '' : selection);
        const firstRerank = q.firstRerankFallback ? '已降级' : !q.firstRerankCompleted ? '未执行'
          : source.firstRerankRank == null ? '未入重排候选' : '#' + source.firstRerankRank + selection;
        const next = !q.supplementRanked ? '未执行' : source.supplementRank == null ? '未进前十' : '#' + source.supplementRank;
        const rerank = q.supplement === 'NOT_NEEDED' ? '未执行' : !q.rerankCompleted ? '未完成'
          : source.rerankRank == null ? '未入重排候选' : '#' + source.rerankRank;
        line.append(identity, metric('首轮加权', first), metric('首轮重排', firstRerank),
            metric('补查加权', next, '补查重排 ' + rerank));
        row.append(line);
      }
      if (!q.evidence.length) row.append(element('p', 'qa-diagnostic-note',
          q.finalStatus == null ? '本次问答未完成，暂无最终引用证据。' : '最终回答没有引用证据。'));
      evidence.append(row);
    }
    if (showRankingHelp) evidence.append(element('p', 'qa-diagnostic-note',
        '每轮从加权前十中选取最多三个窗口。首轮入选表示该窗口已交给作答模型。'));
    body.append(evidence);
  }
  body.append(traceFooter(responseTraceId || d.traceId));
  section.append(body);
  return section;
}
