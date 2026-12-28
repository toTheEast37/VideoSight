import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createQaPanel } from '../../main/resources/static/qa.js';

const html = await readFile(new URL('../../main/resources/static/index.html', import.meta.url), 'utf8');
const traceId = '2130871883636682753';
const asset = { assetId: 14, originalName: '恢复验收课程.mp4' };

class FakeElement {
  constructor(tag) {
    Object.assign(this, { tag, listeners: {}, children: [], dataset: {}, style: {}, textContent: '', open: false });
  }
  addEventListener(event, callback) { this.listeners[event] = callback; }
  replaceChildren(...children) { this.children = children; }
  append(...children) { this.children.push(...children); }
  scrollIntoView() { }
  focus() { }
  set innerHTML(value) { throw Error('问答内容不得作为 HTML 插入'); }
}
function allText(el) { return [el.textContent, ...el.children.map(allText)].join('\n'); }
function find(el, cls) {
  return el.className?.split(' ').includes(cls) ? el : el.children.map(child => find(child, cls)).find(Boolean);
}

function fixture() {
  return {
    assetId: 14, parsePartial: false,
    subquestions: [{ question: '字段叫什么？', status: 'ANSWERED', supplement: 'COMPLETED',
      items: [{ text: '星桥校验号', citations: [{ id: 'ASR-4', kind: 'ASR', startMs: 240000, endMs: 300000, text: '星桥校验号' }] }] }],
    diagnostics: {
      traceId, processingMs: 1500, modelCallCount: 9, modelDurationMs: 1200,
      reportedTokens: 85, usageReportedCalls: 5, modelTimings: [{ node: 'model.answer', calls: 2, durationMs: 600 }],
      slowestCall: { node: 'model.answer', model: 'fixture', durationMs: 400, subquestionIndex: 1, round: 2 },
      windowCount: 5, cacheHits: 0, cacheMisses: 3, noEvidence: false, failures: [],
      subquestions: [{ index: 1, firstStatus: 'INSUFFICIENT_EVIDENCE', finalStatus: 'ANSWERED', supplement: 'COMPLETED',
        supplementRanked: true, rerankCompleted: true,
        evidence: [{ startMs: 240000, citationIds: ['ASR-4'], firstRank: 5, firstSelected: false, supplementRank: 4, rerankRank: 1 }] }]
    }
  };
}

function harness(t) {
  const els = new Map([...html.matchAll(/id="([^"]+)"/g)].map(match => [match[1], new FakeElement('div')]));
  const originalDoc = globalThis.document, originalFetch = globalThis.fetch;
  globalThis.document = { getElementById: id => els.get(id), createElement: tag => new FakeElement(tag) };
  t.after(() => { globalThis.document = originalDoc; globalThis.fetch = originalFetch; });
  const jumps = [];
  const panel = createQaPanel((...args) => jumps.push(args));
  panel.open(asset);
  const ask = question => {
    els.get('qa-question').value = question;
    return els.get('qa-form').listeners.submit({ preventDefault() {} });
  };
  return { result: els.get('qa-result'), notice: els.get('qa-notice'), jumps, panel, els, ask,
    submit: async (body, status = 200) => {
      globalThis.fetch = async () => ({ ok: status < 400, headers: new Headers({ 'X-Trace-Id': traceId }), json: async () => body });
      await ask('字段叫什么？');
    } };
}

test('正常回答保留跳转并默认折叠诊断，最终证据的排名和用量可见', async t => {
  const page = harness(t);
  await page.submit(fixture());
  const diagnostic = find(page.result, 'qa-diagnostics');
  assert.equal(diagnostic.open, false);
  assert.match(allText(diagnostic), /1.50 秒/);
  assert.match(allText(diagnostic), /字段叫什么？/);
  assert.doesNotMatch(allText(diagnostic), /子问题 1/);
  assert.match(allText(diagnostic), /5 \/ 9 次调用报告完整用量/);
  assert.match(allText(diagnostic), /#5 · 未入选/);
  assert.match(allText(diagnostic), /#4/);
  assert.match(allText(diagnostic), /#1/);
  assert.match(allText(diagnostic), new RegExp(traceId));
  find(page.result, 'qa-jump').listeners.click();
  assert.deepEqual(page.jumps, [[asset, 240000]]);
});

test('补证失败及 HTTP 错误显示具体异常；重新提问移除上一条诊断', async t => {
  const page = harness(t);
  const body = fixture();
  const q = body.diagnostics.subquestions[0];
  Object.assign(body.subquestions[0], { status: 'INSUFFICIENT_EVIDENCE', supplement: 'FAILED', items: [] });
  Object.assign(q, { finalStatus: 'INSUFFICIENT_EVIDENCE', supplement: 'FAILED', rerankCompleted: false, evidence: [] });
  body.diagnostics.failures.push({ node: 'model.rerank', subquestionIndex: 1, round: 2, errorCode: 'QA_MODEL_TIMEOUT' });
  await page.submit(body);
  assert.equal(find(page.result, 'qa-diagnostics').open, true);
  assert.match(allText(page.result), /补证失败 · 保留首轮/);
  assert.match(allText(page.result), /QA_MODEL_TIMEOUT/);

  await page.submit({ message: '模型输出无法校验', diagnostics: { ...body.diagnostics,
    subquestions: [{ ...q, question: '字段叫什么？', firstStatus: null, finalStatus: null, supplement: null }],
    failures: [{ node: 'validateReview', subquestionIndex: 1, round: 1, errorCode: 'QA_INVALID_MODEL_RESPONSE', reason: 'QUOTE_NOT_IN_SOURCE' }] } }, 502);
  assert.match(page.notice.textContent, /无法校验/);
  assert.match(allText(page.result), /引文并非原文子串/);
  assert.match(allText(page.result), /字段叫什么？/);
  assert.match(allText(page.result), /本次问答未完成/);
  assert.match(allText(page.result), /0 项补证/);
  assert.doesNotMatch(allText(page.result), /子问题 1/);
  assert.doesNotMatch(allText(page.result), /QA_MODEL_TIMEOUT/);
  assert.equal(find(page.result, 'qa-subquestion'), undefined);
  await page.submit({ ...fixture(), diagnostics: undefined });
  assert.equal(find(page.result, 'qa-diagnostics'), undefined);
  assert.match(allText(page.result), new RegExp(traceId));
});

test('没有用量的请求显示未知，首轮已回答时不显示重排名次', async t => {
  const page = harness(t);
  const body = fixture();
  body.subquestions[0].supplement = 'NOT_NEEDED';
  Object.assign(body.diagnostics, { reportedTokens: null, usageReportedCalls: 0 });
  const q = body.diagnostics.subquestions[0];
  Object.assign(q, { firstStatus: 'ANSWERED', supplement: 'NOT_NEEDED', supplementRanked: false, rerankCompleted: false });
  Object.assign(q.evidence[0], { firstRank: 1, firstSelected: true, supplementRank: null, rerankRank: null });
  await page.submit(body);
  assert.match(allText(page.result), /未知/);
  assert.match(allText(page.result), /未执行/);
  assert.doesNotMatch(allText(page.result), /补证失败/);
});

test('聊天不要求解析结果，基础交流和专题总结无视频问答排名，混合回答按序展示并保留跳转', async t => {
  const page = harness(t);
  const body = fixture();
  const chat = { type: 'CHAT', question: '你好', status: 'ANSWERED', supplement: 'NOT_NEEDED',
    message: '你好，<script>仅按文本显示</script>', items: [] };
  const chatDetail = { index: 1, finalStatus: 'ANSWERED', supplement: 'NOT_NEEDED', evidence: [] };
  await page.submit({ assetId: 14, parseTaskId: null, subquestions: [chat],
    diagnostics: { ...body.diagnostics, subquestions: [chatDetail], windowCount: null } });
  assert.match(allText(page.result), /基础交流/);
  assert.match(allText(page.result), /<script>仅按文本显示/);
  assert.doesNotMatch(allText(page.result), /证据不足|最终回答没有引用|首轮加权|加权前十/);

  const question = { ...body.subquestions[0], type: 'VIDEO_QA' };
  const summary = { ...question, type: 'VIDEO_SUMMARY', scope: 'TOPIC', question: '总结字段校验',
    message: '未覆盖 05:00–06:00。', status: 'PARTIAL', supplement: 'NOT_NEEDED' };
  body.subquestions = [chat, summary, question];
  body.diagnostics.subquestions = [chatDetail, { ...chatDetail, index: 2, finalStatus: 'PARTIAL' },
    { ...body.diagnostics.subquestions[0], index: 3 }];
  await page.submit(body);
  const groups = page.result.children.slice(0, 3);
  assert.deepEqual(groups.map(group => find(group, 'qa-route').textContent), ['基础交流', '专题总结', '视频问答']);
  assert.match(allText(groups[1]), /未覆盖 05:00–06:00/);
  assert.doesNotMatch(allText(groups[1]), /已回答|已识别内容中证据不足/);
  find(groups[1], 'qa-jump').listeners.click();
  assert.deepEqual(page.jumps, [[asset, 240000]]);
  assert.match(allText(page.result), /首轮加权/);
});

test('部分回答按需仅发送子问题，通用解释独立标注并保留视频引用与状态', async t => {
  const page = harness(t);
  const body = fixture();
  const question = '字段校验失败怎么办？';
  Object.assign(body.subquestions[0], { type: 'VIDEO_QA', question, status: 'PARTIAL',
    missingEvidence: '校验失败时的 <重试> 条件' });
  const requests = [];
  globalThis.fetch = async (url, options) => {
    requests.push({ url, options });
    return Response.json(requests.length === 1 ? body : { source: 'GENERAL_KNOWLEDGE', message: '先核对输入。' });
  };
  await page.ask('请总结，并解释字段校验。');
  assert.equal(requests.length, 1);
  assert.match(allText(page.result), /待核实内容\n校验失败时的 <重试> 条件/);
  const button = find(page.result, 'qa-explain');
  await Promise.all([button.listeners.click(), button.listeners.click()]);
  assert.equal(requests.length, 2);
  assert.equal(requests[1].url, '/api/qa/general-explanation');
  assert.equal(requests[1].options.method, 'POST');
  assert.deepEqual(JSON.parse(requests[1].options.body), { question });
  const section = find(page.result, 'qa-general');
  assert.match(allText(section), /以下内容由 AI 根据通用知识生成，未依据视频内容。\n先核对输入。/);
  assert.equal(find(section, 'qa-jump'), undefined);
  assert.equal(find(page.result, 'qa-status-badge').textContent, '部分回答');
  assert.match(allText(find(page.result, 'qa-item')), /星桥校验号/);
  find(page.result, 'qa-jump').listeners.click();
  assert.deepEqual(page.jumps, [[asset, 240000]]);
});

test('通用解释的来源或正文无效、请求失败时允许重试，不改变证据不足状态', async t => {
  const page = harness(t);
  const task = { type: 'VIDEO_QA', question: '什么是 LRU？', items: [],
    status: 'INSUFFICIENT_EVIDENCE', supplement: 'COMPLETED' };
  await page.submit({ assetId: 14, subquestions: [task, { ...task, supplement: 'FAILED' },
    { ...task, type: 'VIDEO_SUMMARY', scope: 'TOPIC' }] });
  const [group, failed, summary] = page.result.children;
  assert.equal(find(failed, 'qa-explain'), undefined);
  assert.equal(find(summary, 'qa-explain'), undefined);
  const button = find(group, 'qa-explain');
  for (const response of [Response.json({ source: 'VIDEO', message: '错误来源' }),
    Response.json({ source: 'GENERAL_KNOWLEDGE', message: '  ' }), new Response(null, { status: 503 })]) {
    globalThis.fetch = async () => response;
    await button.listeners.click();
    assert.equal(button.disabled, false);
    assert.match(allText(group), /暂时无法生成解释/);
    assert.doesNotMatch(allText(group), /错误来源|以下内容/);
  }
  globalThis.fetch = async () => Response.json({ source: 'GENERAL_KNOWLEDGE', message: '最近最少使用。' });
  await button.listeners.click();
  assert.match(allText(group), /最近最少使用/);
  assert.equal(find(group, 'qa-status-badge').textContent, '证据不足');
  assert.equal(find(group, 'qa-item'), undefined);
});

test('新提问、关闭和切换视频均取消通用解释，忽略迟到的结果', async t => {
  const page = harness(t);
  const task = { type: 'VIDEO_QA', question: '什么是 LRU？', items: [],
    status: 'INSUFFICIENT_EVIDENCE', supplement: 'COMPLETED' };
  for (const reset of [() => page.submit(fixture()), () => page.els.get('qa-close').listeners.click(),
    () => page.panel.open({ assetId: 15, originalName: '另一节课' })]) {
    page.panel.open(asset);
    await page.submit({ assetId: 14, subquestions: [task] });
    const previous = find(page.result, 'qa-general');
    let finish, signal;
    globalThis.fetch = (url, options) => new Promise(resolve => {
      finish = resolve;
      signal = options.signal;
    });
    const pending = find(previous, 'qa-explain').listeners.click();
    await reset();
    assert.equal(signal.aborted, true);
    finish(Response.json({ source: 'GENERAL_KNOWLEDGE', message: '旧解释' }));
    await pending;
    assert.doesNotMatch(allText(previous), /旧解释/);
    assert.doesNotMatch(allText(page.result), /旧解释/);
  }
});

test('等待总结时展示当前视频的分段进度，进度查询失败不影响最终回答，完成后停止查询', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const page = harness(t);
  let answer, checks = 0, questions = 0;
  globalThis.fetch = async (url, options) => {
    if (options.method === 'POST') {
      questions++;
      return new Promise(resolve => { answer = resolve; });
    }
    checks++;
    if (checks === 1) throw new Error('查询暂时失败');
    return Response.json({ status: 'RUNNING', completed: 2, total: 5 });
  };
  const pending = page.ask('总结全片');
  await page.ask('重复提交');
  assert.equal(questions, 1);
  for (let step = 0; step < 2; step++) {
    t.mock.timers.tick(2500);
    await new Promise(resolve => setImmediate(resolve));
  }
  assert.equal(page.els.get('qa-progress').hidden, false);
  assert.match(page.els.get('qa-progress-label').textContent, /2 \/ 5/);
  assert.equal(page.els.get('qa-progress-bar').value, 2);
  const body = fixture();
  Object.assign(body.subquestions[0], { type: 'VIDEO_SUMMARY', scope: 'GLOBAL', supplement: 'NOT_NEEDED' });
  answer(Response.json(body));
  await pending;
  assert.equal(page.els.get('qa-progress').hidden, true);
  assert.match(allText(page.result), /全片总结/);
  assert.doesNotMatch(allText(page.result), /查询暂时失败|首轮加权|最终回答没有引用/);
  t.mock.timers.tick(9000);
  assert.equal(checks, 2);
});

test('总结准备失败时展示服务端提示，无引用的空总结不能显示已回答', async t => {
  const page = harness(t);
  const summary = { type: 'VIDEO_SUMMARY', scope: 'GLOBAL', question: '总结视频', status: 'FAILED',
    supplement: 'NOT_NEEDED', items: [], message: '分段摘要准备失败，请稍后重试。' };
  await page.submit({ assetId: 14, subquestions: [summary, { type: 'CHAT', question: '你好',
    supplement: 'NOT_NEEDED', status: 'ANSWERED', items: [], message: '你好，有什么可以帮你？' }] });
  assert.match(allText(page.result), /分段摘要准备失败/);
  assert.match(allText(page.result), /执行失败/);
  assert.match(allText(page.result), /有什么可以帮你/);
  assert.doesNotMatch(allText(page.result), /证据不足/);
  await page.submit({ assetId: 14, subquestions: [{ ...summary, status: 'ANSWERED', message: null }] });
  assert.match(page.notice.textContent, /无法识别/);
  assert.equal(allText(page.result), '');
});

test('切换视频时取消问答和在途进度查询，迟到的结果不能覆盖新视频', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const page = harness(t);
  const requests = [];
  globalThis.fetch = (url, { signal }) => new Promise(resolve => requests.push({ url, signal, resolve }));
  const pending = page.ask('总结');
  t.mock.timers.tick(2500);
  assert.deepEqual(requests.map(r => r.url), ['/api/videos/14/ask/agent', '/api/videos/14/summary-progress']);
  page.panel.open({ assetId: 15, originalName: '其他视频' });
  assert.ok(requests.every(r => r.signal.aborted));
  requests[1].resolve(Response.json({ status: 'RUNNING', completed: 4, total: 5 }));
  requests[0].resolve(Response.json(fixture()));
  await pending;
  assert.equal(page.els.get('qa-progress').hidden, true);
  assert.equal(page.els.get('qa-submit').disabled, false);
  assert.equal(allText(page.result), '');
  assert.equal(page.notice.textContent, '');
  t.mock.timers.tick(9000);
  assert.equal(requests.length, 2);
});

test('首轮和补查分别展示引用窗口的重排名次及首轮实际入选状态', async t => {
  const page = harness(t);
  const body = fixture();
  const q = body.diagnostics.subquestions[0];
  Object.assign(q, { firstRerankCompleted: true, firstRerankFallback: false });
  q.evidence[0].firstRerankRank = 4;
  await page.submit(body);
  const text = allText(find(page.result, 'qa-rank-row'));
  assert.match(text, /首轮加权\s+#5\s+首轮重排\s+#4 · 未入选/);
  assert.match(text, /补查加权\s+#4\s+补查重排 #1/);

  body.subquestions[0].supplement = 'NOT_NEEDED';
  Object.assign(q, { firstStatus: 'ANSWERED', supplement: 'NOT_NEEDED', supplementRanked: false, rerankCompleted: false });
  Object.assign(q.evidence[0], { firstRerankRank: 1, firstSelected: true, supplementRank: null, rerankRank: null });
  await page.submit(body);
  const direct = allText(find(page.result, 'qa-rank-row'));
  assert.match(direct, /首轮加权\s+#5\s+首轮重排\s+#1 · 已入选/);
  assert.match(direct, /补查重排 未执行/);
});

test('首轮重排超时后展示加权降级及实际入选，不误报补证失败', async t => {
  const page = harness(t);
  const body = fixture();
  body.subquestions[0].supplement = 'NOT_NEEDED';
  const q = body.diagnostics.subquestions[0];
  Object.assign(q, { firstStatus: 'ANSWERED', firstRerankCompleted: false, firstRerankFallback: true,
    supplement: 'NOT_NEEDED', supplementRanked: false, rerankCompleted: false });
  Object.assign(q.evidence[0], { firstRank: 2, firstSelected: true, firstRerankRank: null, supplementRank: null, rerankRank: null });
  body.diagnostics.failures.push({ node: 'model.rerank', subquestionIndex: 1, round: 1, errorCode: 'QA_MODEL_TIMEOUT' });
  await page.submit(body);
  const diagnostics = find(page.result, 'qa-diagnostics');
  assert.equal(diagnostics.open, true);
  assert.match(allText(diagnostics), /首轮重排失败，已改用加权前三/);
  assert.match(allText(diagnostics), /首轮加权\s+#2 · 已入选\s+首轮重排\s+已降级/);
  assert.doesNotMatch(allText(diagnostics), /补证失败/);
});
