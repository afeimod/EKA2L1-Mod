import test from 'node:test';
import assert from 'node:assert/strict';
import { initialState, foldState, shouldCompact, selectRange } from '../state.js';
import { apply } from '../index.js';

const config = { threshold: 80, retainSteps: 10, retryAfterSteps: 10 };
const assistant = (seq, step, options = {}) => ({
  type: 'assistant/message', seq, data: {
    turn: 1, step, message: { content: [{ type: 'text', text: `Step ${step}` }] }, ...options,
  },
});
function history(count) {
  const events = [{ type: 'system/message', seq: 0, data: { message: { content: [] } } }];
  const nodes = [0];
  for (let step = 1; step <= count; step += 1) {
    events.push({ type: 'step/start', seq: events.length, data: { turn: 1, step } });
    const message = assistant(events.length, step);
    events.push(message); nodes.push(message.seq);
    events.push({ type: 'step/end', seq: events.length, data: { turn: 1, step } });
  }
  const session = { surface: { nodes }, eventAt: seq => events[seq], events };
  return { session, state: events.reduce(foldState, initialState()) };
}

test('threshold fires at 80 completed model outputs, not at 79', () => {
  assert.equal(shouldCompact(history(79).state, config), false);
  assert.equal(shouldCompact(history(80).state, config), true);
});

test('retries, interrupted output, synthetic step/end and unrelated events do not count', () => {
  const first = foldState(initialState(), assistant(1, 1));
  assert.equal(foldState(first, assistant(2, 1)), first);
  assert.equal(foldState(first, assistant(3, 2, { interrupted: true })), first);
  for (const type of ['step/end', 'assistant/attempt', 'tool/result', 'turn/end']) {
    assert.equal(foldState(first, { type, seq: 4, data: {} }), first);
  }
});

test('successful compaction resets only the period count; failure backs off', () => {
  let state = history(100).state;
  state = foldState(state, { type: 'compaction/start', data: { compactionId: 'a' } });
  assert.equal(shouldCompact(state, config), false);
  state = foldState(state, { type: 'compaction/end', data: { compactionId: 'a', error: 'offline' } });
  assert.equal(state.steps, 100);
  assert.equal(shouldCompact(state, config), false);
  for (let step = 101; step <= 110; step += 1) state = foldState(state, assistant(step * 3, step));
  assert.equal(shouldCompact(state, config), true);
  state = foldState(state, { type: 'compaction/start', data: { compactionId: 'b' } });
  state = foldState(state, { type: 'compaction/end', data: { compactionId: 'b' } });
  assert.equal(state.steps, 0);
  assert.equal(state.total, 110);
  assert.equal(state.compactions, 1);
  assert.equal(state.error, null);
});

test('empty-string errors are failures and mismatched transaction ids cannot reset counts', () => {
  let state = foldState(history(100).state, { type: 'compaction/start', data: { compactionId: 'a' } });
  assert.equal(foldState(state, { type: 'compaction/end', data: { compactionId: 'other' } }), state);
  state = foldState(state, { type: 'compaction/end', data: { compactionId: 'a', error: '' } });
  assert.equal(state.steps, 100);
  assert.equal(state.compactions, 0);
});

test('replay and checkpoint-tail restore match; resume clears stale active transactions', () => {
  const { session } = history(100);
  const first = session.events.slice(0, 151).reduce(foldState, initialState());
  const restored = session.events.slice(151).reduce(foldState, JSON.parse(JSON.stringify(first)));
  assert.deepEqual(restored, session.events.reduce(foldState, initialState()));
  const active = foldState(restored, { type: 'compaction/start', data: { compactionId: 'orphan' } });
  const resumed = foldState(active, { type: 'session/end-seed', data: {} });
  assert.equal(resumed.active, null);
  assert.equal(resumed.steps, 100);
});

test('range retains exactly the last 10 steps when boundaries are balanced', () => {
  const { session, state } = history(100);
  const range = selectRange(session, state, 10);
  assert.equal(range.start, 2);
  assert.equal(session.eventAt(range.end).data.step, 90);
  assert.equal(session.surface.nodes.slice(session.surface.nodes.indexOf(range.end) + 1).length, 10);
});

test('range follows surface order with a new checkpoint seq before old retained nodes', () => {
  const { session, state } = history(100);
  const checkpoint = {
    type: 'user/message', seq: 500, data: { source: { kind: 'compact-checkpoint' } },
    surfaceOp: { op: 'replace', startSeq: 2, endSeq: 149 },
    sourceEventSeqs: session.surface.nodes.slice(1, 51),
  };
  session.events[500] = checkpoint;
  session.surface.nodes = [0, 500, ...session.surface.nodes.slice(51)];
  const range = selectRange(session, state, 10);
  assert.equal(range.start, 500);
  assert.equal(session.eventAt(range.end).data.step, 90);
  assert.ok(range.start > range.end);
});

test('a checkpoint containing protected recent steps is retained, including nested provenance', () => {
  const { session, state } = history(100);
  const protectedSeq = state.recent.at(-10).seq;
  session.events[400] = {
    type: 'user/message', seq: 400, data: { source: { kind: 'compact-checkpoint' } },
    sourceEventSeqs: [protectedSeq], surfaceOp: { op: 'replace' },
  };
  session.events[500] = {
    type: 'user/message', seq: 500, data: { source: { kind: 'compact-checkpoint' } },
    sourceEventSeqs: [400], surfaceOp: { op: 'replace' },
  };
  session.surface.nodes = [0, 2, 5, 500, ...session.surface.nodes.slice(92)];
  assert.deepEqual(selectRange(session, state, 10), { start: 2, end: 5 });
});

test('range expands retained tail to keep a cross-boundary tool-call/result group whole', () => {
  const events = new Map([
    [0, { type: 'system/message', seq: 0, data: {} }],
    [1, assistant(1, 1)], [2, assistant(2, 2)],
    [3, assistant(3, 3, { message: { content: [{ type: 'tool-call', id: 'a' }] } })],
    [4, { type: 'tool/result', seq: 4, data: {} }], [5, assistant(5, 4)],
  ]);
  const session = { surface: { nodes: [...events.keys()] }, eventAt: seq => events.get(seq) };
  const state = { ...initialState(), recent: [{ start: 4, seq: 5 }] };
  assert.deepEqual(selectRange(session, state, 1), { start: 1, end: 2 });
});

test('too little history produces no range and no request', () => {
  const { session, state } = history(10);
  assert.equal(selectRange(session, state, 10), null);
});

function fakeContext(session, engine) {
  const hooks = new Map();
  const cleanup = [];
  const warnings = [];
  return {
    hooks, cleanup, warnings,
    compaction: engine,
    sessionProjections: {
      async register(definition) {
        return { stateOf: () => session.events.reduce(definition.apply, definition.init()) };
      },
    },
    on(name, listener) { hooks.set(name, listener); },
    effect(effect) { cleanup.push(effect()); },
    logger: { warn: warning => warnings.push(warning) },
  };
}

test('Host admission waits through step 79 and compacts at step 80 without resetting restored progress', async () => {
  const { session } = history(79);
  let calls = 0;
  const engine = { async compactRegion() { calls += 1; } };
  const ctx = fakeContext(session, engine);
  await apply(ctx, config);
  const payload = { agent: { session, ctx: { get: () => engine } }, signal: new AbortController().signal };
  const decision = { kind: 'enter', messages: [] };
  const listener = ctx.hooks.get('agent/pre-step');
  assert.equal(await listener(payload, async () => decision), decision);
  assert.equal(calls, 0);
  const start = session.events.length;
  session.events.push({ type: 'step/start', seq: start, data: { turn: 1, step: 80 } });
  session.events.push(assistant(start + 1, 80));
  session.surface.nodes.push(start + 1);
  assert.equal(await listener(payload, async () => decision), decision);
  assert.equal(calls, 1);
  assert.equal(session.events.reduce(foldState, initialState()).steps, 80);
  for (const dispose of ctx.cleanup) await dispose();
});

test('Host integration compacts once at admission and preserves downstream decision', async () => {
  const { session } = history(100);
  const calls = [];
  const engine = { async compactRegion(...args) {
    calls.push(args);
    session.events.push({ type: 'compaction/start', data: { compactionId: 'a' } });
    session.events.push({ type: 'compaction/end', data: { compactionId: 'a' } });
  } };
  const ctx = fakeContext(session, engine);
  await apply(ctx, config);
  const signal = new AbortController().signal;
  const agent = { session, ctx: { get: () => engine } };
  const decision = { kind: 'enter', messages: ['preserved'], startsRequestSeries: true };
  const listener = ctx.hooks.get('agent/pre-step');
  assert.equal(await listener({ agent, signal }, async () => decision), decision);
  assert.equal(await listener({ agent, signal }, async () => decision), decision);
  assert.equal(calls.length, 1);
  assert.equal(calls[0][2], agent);
  assert.equal(calls[0][3].aborted, false);
  for (const dispose of ctx.cleanup) await dispose();
});

test('backend failure continues the normal turn and avoids a tight retry loop', async () => {
  const { session } = history(100);
  let calls = 0;
  const engine = { async compactRegion() { calls += 1; throw new Error('backend down'); } };
  const ctx = fakeContext(session, engine);
  await apply(ctx, config);
  const agent = { session, ctx: { get: () => engine } };
  const payload = { agent, signal: new AbortController().signal };
  const decision = { kind: 'enter', messages: [] };
  for (let i = 0; i < 3; i += 1) {
    assert.equal(await ctx.hooks.get('agent/pre-step')(payload, async () => decision), decision);
  }
  assert.equal(calls, 1);
  assert.equal(ctx.warnings.length, 1);
  for (const dispose of ctx.cleanup) await dispose();
});

test('plugin unload cancels only its summary and continues the main conversation', { timeout: 2000 }, async () => {
  const { session } = history(100);
  let entered;
  const started = new Promise(resolve => { entered = resolve; });
  const engine = { async compactRegion(_a, _b, _agent, signal) {
    entered();
    await new Promise((_resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }));
  } };
  const ctx = fakeContext(session, engine);
  await apply(ctx, config);
  const decision = { kind: 'enter', messages: [] };
  const pending = ctx.hooks.get('agent/pre-step')({
    agent: { session, ctx: { get: () => engine } }, signal: new AbortController().signal,
  }, async () => decision);
  await started;
  for (const dispose of ctx.cleanup) await dispose();
  assert.equal(await pending, decision);
  assert.equal(ctx.warnings.length, 0);
});

test('projection read failure does not block normal admission', async () => {
  const { session } = history(100);
  const ctx = fakeContext(session, {});
  ctx.sessionProjections.register = async () => ({ stateOf() { throw new Error('projection unavailable'); } });
  await apply(ctx, config);
  const decision = { kind: 'enter', messages: [] };
  assert.equal(await ctx.hooks.get('agent/pre-step')({
    agent: { session }, signal: new AbortController().signal,
  }, async () => decision), decision);
  assert.equal(ctx.warnings.length, 1);
  for (const dispose of ctx.cleanup) await dispose();
});

test('cancellation reaches the backend and never admits the next step', async () => {
  const { session } = history(100);
  const abort = new AbortController();
  const engine = { async compactRegion(_start, _end, _agent, signal) {
    abort.abort(new Error('stopped'));
    signal.throwIfAborted();
  } };
  const ctx = fakeContext(session, engine);
  await apply(ctx, config);
  let admitted = false;
  await assert.rejects(ctx.hooks.get('agent/pre-step')({
    agent: { session, ctx: { get: () => engine } }, signal: abort.signal,
  }, async () => { admitted = true; }), /stopped/);
  assert.equal(admitted, false);
  for (const dispose of ctx.cleanup) await dispose();
});
