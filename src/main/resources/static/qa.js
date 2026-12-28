import { formatSourceTime } from './parse-core.mjs';
import { renderQaDiagnostics } from './qa-diagnostics.js';

const statuses = new Set(['ANSWERED', 'PARTIAL', 'INSUFFICIENT_EVIDENCE', 'FAILED']);
const supplements = new Set(['NOT_NEEDED', 'COMPLETED', 'FAILED']);
const progressIntervalMs = 2500;

function routeLabel({ type, scope }) {
  if (type === 'CHAT') return '基础交流';
  if (type === 'VIDEO_SUMMARY') return scope === 'TOPIC' ? '专题总结' : '全片总结';
  return '视频问答';
}

function validTask(task) {
  if (typeof task?.question !== 'string' || !statuses.has(task.status) || !supplements.has(task.supplement)
      || !Array.isArray(task.items)) return false;
  if (task.type === 'VIDEO_SUMMARY' && !['GLOBAL', 'TOPIC'].includes(task.scope)) return false;
  if (task.type === 'CHAT' || task.status === 'FAILED') {
    return typeof task.message === 'string' && task.message.trim() && !task.items.length;
  }
  if (task.status === 'ANSWERED' && !task.items.length) return false;
  return task.items.every(item => typeof item?.text === 'string' && item.text.trim()
    && Array.isArray(item.citations) && item.citations.length > 0);
}

function generalExplanation(question, signal) {
  const section = document.createElement('aside');
  section.className = 'qa-general';
  const button = document.createElement('button');
  button.type = 'button';
  button.className = 'button button-secondary qa-explain';
  button.textContent = '用通用知识解释';
  const hint = document.createElement('span');
  hint.textContent = '仅发送这条子问题，不使用视频内容。';
  section.append(button, hint);
  button.addEventListener('click', async () => {
    if (button.disabled || signal.aborted) return;
    button.disabled = true;
    button.textContent = '正在生成解释…';
    hint.textContent = '';
    try {
      const response = await fetch('/api/qa/general-explanation', {
        method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({ question }), signal, credentials: 'same-origin'
      });
      const result = response.ok && await response.json();
      if (signal.aborted) return;
      if (result?.source !== 'GENERAL_KNOWLEDGE' || typeof result.message !== 'string' || !result.message.trim()) {
        throw new Error('通用知识解释缺少来源或正文');
      }
      const label = document.createElement('strong');
      label.textContent = '以下内容由 AI 根据通用知识生成，未依据视频内容。';
      const text = document.createElement('p');
      text.textContent = result.message;
      section.dataset.state = 'ready';
      section.replaceChildren(label, text);
    } catch {
      if (signal.aborted) return;
      button.disabled = false;
      button.textContent = '重新生成通用解释';
      hint.textContent = '暂时无法生成解释，请稍后重试。';
    }
  });
  return section;
}

export function createQaPanel(openPreview) {
  const ids = ['qa-panel', 'qa-asset', 'qa-close', 'qa-form', 'qa-question', 'qa-submit', 'qa-notice',
    'qa-progress', 'qa-progress-label', 'qa-progress-bar', 'qa-result'];
  const ui = Object.fromEntries(ids.map(id => [id, document.getElementById(id)]));
  let asset;
  let request;
  // 视频问答结束后仍可按子问题请求通用解释，同一批结果共用取消信号。
  let explanations = new AbortController();

  function notice(message, tone = '') {
    ui['qa-notice'].textContent = message;
    ui['qa-notice'].dataset.tone = tone;
  }

  function trackProgress(assetId, signal) {
    // 这是当前视频的后台摘要进度。问答是否成功只看本次 POST 的结果。
    let timer = setTimeout(poll, progressIntervalMs);
    signal.addEventListener('abort', () => {
      clearTimeout(timer);
      ui['qa-progress'].hidden = true;
    }, { once: true });

    async function poll() {
      try {
        const response = await fetch(`/api/videos/${encodeURIComponent(assetId)}/summary-progress`, {
          headers: { Accept: 'application/json' }, signal, cache: 'no-store', credentials: 'same-origin'
        });
        const progress = response.ok && await response.json();
        if (signal.aborted) return;
        if (progress) showProgress(progress);
      } catch {
        // 查询进度失败不打断问答。
      }
      if (!signal.aborted) timer = setTimeout(poll, progressIntervalMs);
    }
  }

  function showProgress({ status, completed, total }) {
    const panel = ui['qa-progress'];
    const bar = ui['qa-progress-bar'];
    const label = ui['qa-progress-label'];
    if (status === 'IDLE') {
      panel.hidden = true;
      return;
    }
    let text;
    if (status === 'RUNNING' || status === 'PREPARING') {
      panel.hidden = false;
      const known = Number.isSafeInteger(total) && Number.isSafeInteger(completed)
        && total > 0 && completed >= 0 && completed <= total;
      bar.hidden = !known;
      if (known) {
        bar.max = total;
        bar.value = completed;
      }
      text = known ? `此视频的分段摘要已完成 ${completed} / ${total} 段` : '正在准备此视频的分段摘要…';
    } else if (!panel.hidden && (status === 'READY' || status === 'FAILED')) {
      bar.hidden = true;
      text = status === 'READY' ? '此视频的分段摘要已就绪。' : '此视频的分段摘要准备失败。';
    }
    if (text && text !== label.textContent) label.textContent = text;
  }

  function clearResults() {
    explanations.abort();
    explanations = new AbortController();
    ui['qa-result'].replaceChildren();
  }

  function clear() {
    request?.abort();
    request = undefined;
    ui['qa-question'].value = '';
    ui['qa-submit'].disabled = false;
    ui['qa-submit'].textContent = '发送提问';
    clearResults();
    notice('');
  }

  function render(result, selected, traceId) {
    if (result.assetId !== selected.assetId || !Array.isArray(result.subquestions) || !result.subquestions.length
      || !result.subquestions.every(validTask)) {
      throw new Error('问答服务返回的结果无法识别。');
    }
    const usesVideo = result.subquestions.some(item => item.type !== 'CHAT');
    notice(result.parsePartial && usesVideo ? '视频有部分识别未完成，本次使用已保存的文字。' : '');
    for (const subquestion of result.subquestions) {
      const group = document.createElement('section');
      group.className = 'qa-subquestion';
      const route = document.createElement('p');
      route.className = 'qa-route';
      route.textContent = routeLabel(subquestion);
      const heading = document.createElement('h3');
      heading.textContent = subquestion.question;
      const header = document.createElement('div');
      header.className = 'qa-answer-heading';
      const badge = document.createElement('span');
      badge.className = 'qa-status-badge';
      badge.dataset.tone = subquestion.status === 'ANSWERED' ? 'success' : 'warning';
      badge.textContent = { ANSWERED: '已回答', PARTIAL: '部分回答', INSUFFICIENT_EVIDENCE: '证据不足',
        FAILED: '执行失败' }[subquestion.status];
      header.append(heading, badge);
      group.append(route, header);
      const canExplain = subquestion.type === 'VIDEO_QA' && subquestion.supplement !== 'FAILED'
        && ['PARTIAL', 'INSUFFICIENT_EVIDENCE'].includes(subquestion.status);
      const gap = canExplain && typeof subquestion.missingEvidence === 'string' && subquestion.missingEvidence.trim();
      if (subquestion.message) {
        const message = document.createElement('p');
        message.className = subquestion.type === 'CHAT' ? 'qa-item qa-answer' : 'qa-subquestion-status';
        if (subquestion.status !== 'ANSWERED') message.dataset.tone = 'warning';
        message.textContent = subquestion.message;
        group.append(message);
      } else if (!gap && (subquestion.status !== 'ANSWERED' || subquestion.supplement === 'COMPLETED')) {
        const state = document.createElement('p');
        state.className = 'qa-subquestion-status';
        if (subquestion.supplement === 'FAILED') {
          state.textContent = '本次补证失败，尚未确认的部分无法回答。';
        } else if (subquestion.status === 'ANSWERED') {
          state.textContent = '补查一次后找到证据。';
        } else {
          state.textContent = subquestion.supplement === 'COMPLETED'
            ? '补查一次后，仍有内容证据不足。' : '该视频的已识别内容中证据不足。';
        }
        group.append(state);
      }
      for (const item of subquestion.items) group.append(renderItem(item, selected));
      if (gap) {
        const missing = document.createElement('p');
        missing.className = 'qa-subquestion-status';
        missing.dataset.tone = 'warning';
        missing.textContent = `待核实内容\n${gap}`;
        group.append(missing);
      }
      if (canExplain) group.append(generalExplanation(subquestion.question, explanations.signal));
      ui['qa-result'].append(group);
    }
    appendDiagnostics(result.diagnostics, traceId, result.subquestions);
  }

  function appendDiagnostics(diagnostics, traceId, subquestions) {
    const detail = renderQaDiagnostics(diagnostics, traceId, subquestions);
    if (detail) ui['qa-result'].append(detail);
  }

  function renderItem(item, selected) {
    const section = document.createElement('article');
    section.className = 'qa-item';
    const answer = document.createElement('p');
    answer.className = 'qa-answer';
    answer.textContent = item.text;
    section.append(answer);
    for (const source of item.citations) {
      const quote = document.createElement('blockquote');
      const jump = document.createElement('button');
      const from = formatSourceTime(source.startMs);
      const range = source.kind === 'ASR' ? `${from}–${formatSourceTime(source.endMs)}` : from;
      jump.type = 'button';
      jump.className = 'text-button qa-jump';
      jump.textContent = `${source.kind === 'ASR' ? '语音片段（ASR）' : '画面采样（OCR）'} · ${range} ↗`;
      jump.addEventListener('click', () => openPreview(selected, source.startMs));
      const text = document.createElement('p');
      text.className = 'parse-text';
      text.textContent = source.text;
      const sourceId = document.createElement('span');
      sourceId.className = 'qa-source-id';
      sourceId.textContent = source.id || '';
      const quoteHeading = document.createElement('div');
      quoteHeading.className = 'qa-quote-heading';
      quoteHeading.append(jump, sourceId);
      quote.append(quoteHeading, text);
      section.append(quote);
    }
    return section;
  }

  ui['qa-close'].addEventListener('click', () => {
    clear();
    asset = undefined;
    ui['qa-panel'].hidden = true;
  });

  ui['qa-form'].addEventListener('submit', async event => {
    event.preventDefault();
    const question = ui['qa-question'].value.trim();
    if (request || !asset || !question) return;
    const selected = asset;
    const pending = new AbortController();
    request = pending;
    // 多个子问题和补证串行执行；整次请求的等待时间要覆盖多次模型调用。
    const timeout = setTimeout(() => pending.abort(), 60 * 60 * 1000);
    ui['qa-submit'].disabled = true;
    ui['qa-submit'].textContent = '正在处理…';
    clearResults();
    notice('正在处理你的提问…');
    trackProgress(selected.assetId, pending.signal);
    try {
      const response = await fetch(`/api/videos/${encodeURIComponent(selected.assetId)}/ask/agent`, {
        method: 'POST', headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({ question }), signal: pending.signal, credentials: 'same-origin'
      });
      const result = await response.json().catch(() => null);
      if (request !== pending) return;
      const traceId = response.headers.get('X-Trace-Id');
      if (!response.ok || !result) {
        notice(result?.message || '问答服务暂不可用，请稍后再试。', 'error');
        appendDiagnostics(result?.diagnostics, traceId);
        return;
      }
      render(result, selected, traceId);
    } catch (error) {
      if (request === pending) notice(pending.signal.aborted ? '问答请求等待超时，后端可能仍在处理。' : error.message, 'error');
    } finally {
      clearTimeout(timeout);
      pending.abort();
      if (request === pending) {
        request = undefined;
        ui['qa-submit'].disabled = false;
        ui['qa-submit'].textContent = '发送提问';
      }
    }
  });

  return {
    open(selected) {
      if (asset?.assetId !== selected.assetId) clear();
      asset = selected;
      ui['qa-asset'].textContent = selected.originalName;
      ui['qa-panel'].hidden = false;
      ui['qa-panel'].scrollIntoView({ block: 'nearest', behavior: 'smooth' });
      ui['qa-question'].focus({ preventScroll: true });
    }
  };
}
