import z from '@deepseek-ai/schemastery';
import { z as schema } from 'zod';
import { PROJECTION_KEY, initialState, foldState, shouldCompact, selectRange } from './state.js';

export const inject = ['sessionProjections', 'compaction'];
export const Config = z.object({
  threshold: z.number().step(1).min(2).default(80),
  retainSteps: z.number().step(1).min(1).max(100).default(10),
  retryAfterSteps: z.number().step(1).min(1).default(10),
});

export async function apply(ctx, config) {
  if (config.retainSteps >= config.threshold) {
    throw new Error('retainSteps must be smaller than threshold');
  }
  const stateSchema = schema.object({
    steps: schema.number().int().nonnegative(), total: schema.number().int().nonnegative(),
    compactions: schema.number().int().nonnegative(), lastStep: schema.string().nullable(),
    currentStart: schema.number().int().nonnegative(),
    recent: schema.array(schema.object({ start: schema.number(), seq: schema.number() })),
    active: schema.string().nullable(), attemptAt: schema.number().nullable(), error: schema.string().nullable(),
  });
  const projection = await ctx.sessionProjections.register({
    key: PROJECTION_KEY, stateSchema, stateVersion: 1,
    init: initialState, apply: foldState,
    wire: {
      summary: false,
      viewSchema: schema.object({
        steps: schema.number(), total: schema.number(), compactions: schema.number(),
        active: schema.string().nullable(), error: schema.string().nullable(),
        threshold: schema.number(), retainSteps: schema.number(), retryIn: schema.number(),
      }),
      view: (() => {
        const cache = new WeakMap();
        return state => {
          if (!cache.has(state)) cache.set(state, {
            steps: state.steps, total: state.total, compactions: state.compactions,
            active: state.active, error: state.error,
            threshold: config.threshold, retainSteps: config.retainSteps,
            retryIn: state.error !== null && state.attemptAt !== null
              ? Math.max(0, config.retryAfterSteps - (state.total - state.attemptAt)) : 0,
          });
          return cache.get(state);
        };
      })(),
    },
  });
  const lifetime = new AbortController();
  const running = new Set();
  const attempted = new WeakMap();
  ctx.on('agent/pre-step', async ({ agent, signal }, next) => {
    signal.throwIfAborted();
    if (lifetime.signal.aborted) return next();
    const operationSignal = AbortSignal.any([signal, lifetime.signal]);
    let operation;
    try {
      const state = projection.stateOf(agent.session);
      if (!shouldCompact(state, config)) return next();
      // Also back off failures before the backend could write its start marker.
      const previous = attempted.get(agent.session);
      if (previous !== undefined && state.total - previous < config.retryAfterSteps) return next();
      const range = selectRange(agent.session, state, config.retainSteps);
      if (range === null) return next();
      attempted.set(agent.session, state.total);
      const engine = agent.ctx.get('compaction') ?? ctx.compaction;
      operation = engine.compactRegion(range.start, range.end, agent, operationSignal);
      running.add(operation);
      await operation;
      attempted.delete(agent.session);
    } catch (error) {
      signal.throwIfAborted();
      if (!lifetime.signal.aborted) {
        ctx.logger.warn(`${config.threshold}-step compaction failed; continuing with current history: ${error instanceof Error ? error.message : String(error)}`);
      }
    } finally {
      if (operation !== undefined) running.delete(operation);
    }
    // Preserve the entire downstream admission decision, including request-series metadata.
    return next();
  });
  ctx.effect(() => async () => {
    lifetime.abort(new Error('Session auto compaction plugin unloaded'));
    await Promise.allSettled([...running]);
  });
}
