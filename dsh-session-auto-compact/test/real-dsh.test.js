import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
import { join } from 'node:path';
import { initialState, foldState, selectRange } from '../state.js';

const anchor = process.env.DSH_INSTALL_DIR;
test('real DSH transaction preserves 10 steps across two compaction cycles', { skip: !anchor }, async () => {
  const requireDSH = createRequire(join(anchor, 'package.json'));
  const load = name => import(pathToFileURL(requireDSH.resolve(name)).href);
  const { Context } = await load('@deepseek-ai/cordis');
  const { Session } = await load('@deepseek-ai/dsh-session');
  const { TokenMeter } = await load('@deepseek-ai/dsh-token-meter');
  const { BasicCompactionEngine } = await load('@deepseek-ai/dsh-compaction-basic');
  class StubEngine extends BasicCompactionEngine {
    async summarize() {
      return { summary: [{ type: 'text', text: 'A compact checkpoint.' }], provider: 'stub', model: 'stub' };
    }
  }
  const ctx = new Context();
  new TokenMeter(ctx);
  const engine = new StubEngine(ctx, { auto: false });
  try {
    const session = Session.create('local-auto-compact-regression');
    session.append('turn/start', { turn: 1 });
    session.append('user/message', {
      id: 'initial-user', role: 'user', source: { kind: 'user' },
      content: [{ type: 'text', text: 'Initial task details. '.repeat(100) }],
    }, { surfaceOp: 'append' });
    const agent = { session, options: {} };
    const appendSteps = (from, to) => {
      for (let step = from; step <= to; step += 1) {
        session.append('step/start', { turn: 1, step });
        session.append('assistant/message', {
          turn: 1, step, stream: [],
          message: {
            id: `assistant-${step}`, role: 'assistant', source: { kind: 'model', provider: 'stub', model: 'stub' },
            content: [{ type: 'text', text: `Step ${step} details. `.repeat(100) }],
          },
        }, { surfaceOp: 'append' });
        session.append('step/end', { turn: 1, step });
      }
    };
    for (const from of [1, 81]) {
      appendSteps(from, from + 79);
      const state = session.snapshotEvents().reduce(foldState, initialState());
      assert.equal(state.steps, 80);
      const retained = session.surface.nodes.slice(-10);
      const range = selectRange(session, state, 10);
      assert.ok(range);
      if (from === 81) {
        assert.ok(session.surface.nodes.some((seq, index, nodes) => index > 0 && seq < nodes[index - 1]),
          'surface contains a new checkpoint before older retained nodes');
      }
      const result = await engine.compactRegion(range.start, range.end, agent);
      assert.equal(session.eventAt(result.endSeq).data.error, undefined);
      assert.deepEqual(session.surface.nodes.slice(-10), retained);
      assert.equal(session.surface.nodes.length, 11);
      const reset = session.snapshotEvents().reduce(foldState, initialState());
      assert.equal(reset.steps, 0);
      assert.equal(reset.compactions, from === 1 ? 1 : 2);
      const restored = Session.create(`restored-${from}`, session.snapshotEvents());
      assert.deepEqual(restored.snapshotEvents().reduce(foldState, initialState()), reset);
    }
  } finally {
    await ctx.fiber.dispose();
  }
});
