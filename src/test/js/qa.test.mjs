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
  return { result: els.get('qa-result'), notice: els.get('qa-notice'), jumps, panel,
    submit: async (body, status = 200) => {
      globalThis.fetch = async () => ({ ok: status < 400, headers: new Headers({ 'X-Trace-Id': traceId }), json: async () => body });
      els.get('qa-question').value = '字段叫什么？';
      await els.get('qa-form').listeners.submit({ preventDefault() {} });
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
