// Plain JSON derived exclusively from committed DSH session events.
export const PROJECTION_KEY = 'localAutoCompact100';
export const RECENT_LIMIT = 100;

export function initialState() {
  return {
    steps: 0, total: 0, compactions: 0,
    lastStep: null, currentStart: 0, recent: [],
    active: null, attemptAt: null, error: null,
  };
}

export function foldState(state, event) {
  switch (event.type) {
    case 'step/start':
      return { ...state, currentStart: event.seq };
    case 'assistant/message': {
      if (event.data.interrupted === true) return state;
      const key = `${event.data.turn}:${event.data.step}`;
      if (key === state.lastStep) return state;
      return {
        ...state, steps: state.steps + 1, total: state.total + 1, lastStep: key,
        recent: [...state.recent, { start: state.currentStart, seq: event.seq }].slice(-RECENT_LIMIT),
      };
    }
    case 'compaction/start':
      return { ...state, active: event.data.compactionId, attemptAt: state.total, error: null };
    case 'compaction/end':
      if (state.active !== event.data.compactionId) return state;
      if (event.data.error !== undefined) {
        return { ...state, active: null, error: event.data.error };
      }
      return { ...state, active: null, steps: 0, compactions: state.compactions + 1, error: null };
    case 'session/end-seed':
      // A prior process's orphaned transaction is not a live compaction lock.
      return state.active === null ? state : { ...state, active: null };
    default:
      return state;
  }
}

export function shouldCompact(state, config) {
  return state.active === null && state.steps >= config.threshold
    && (state.error === null || state.attemptAt === null
      || state.total - state.attemptAt >= config.retryAfterSteps);
}

const SURFACE_TYPES = new Set(['system/message', 'developer/message', 'user/message', 'assistant/message', 'tool/result']);

// Follow replacement provenance rather than treating a new seq as new history.
// Transaction markers in sourceEventSeqs are not conversation content.
function recentSourceReader(session, retainedStart) {
  const cache = new Map();
  const visiting = new Set();
  return function touchesRecent(event) {
    if (cache.has(event.seq)) return cache.get(event.seq);
    if (visiting.has(event.seq)) return true; // Unknown/cyclic provenance: retain conservatively.
    visiting.add(event.seq);
    const sources = (event.sourceEventSeqs ?? [])
      .map(seq => session.eventAt(seq))
      .filter(source => source !== undefined && SURFACE_TYPES.has(source.type));
    const replacement = typeof event.surfaceOp === 'object' && event.surfaceOp?.op === 'replace';
    const checkpoint = event.type === 'user/message' && event.data.source?.kind === 'compact-checkpoint';
    const result = sources.length > 0 && (replacement || checkpoint)
      ? sources.some(touchesRecent)
      : checkpoint ? true : event.seq >= retainedStart;
    visiting.delete(event.seq);
    cache.set(event.seq, result);
    return result;
  };
}

// Read current surface order: generated replacement seqs need not be monotonic.
// Build cuts in one pass so no tool-call/result group can straddle a boundary.
export function selectRange(session, state, retainSteps) {
  const nodes = session.surface.nodes;
  if (nodes.length < 3 || state.recent.length < retainSteps) return null;
  const events = nodes.map(seq => session.eventAt(seq));
  if (events.some(event => event === undefined)) throw new Error('Missing session surface event');
  const first = events[0].type === 'system/message' ? 1 : 0;
  const retainedStart = state.recent.at(-retainSteps).start;
  // Preserve any existing checkpoint/replacement that contains protected steps.
  const touchesRecent = recentSourceReader(session, retainedStart);
  let keep = events.findIndex((event, index) => index >= first && touchesRecent(event));
  if (keep < 0) return null;
  let pending = 0;
  const balanced = [true];
  for (const event of events) {
    if (event.type === 'assistant/message') {
      pending += event.data.message.content.filter(block => block.type === 'tool-call').length;
    } else if (event.type === 'tool/result') {
      pending -= 1;
    }
    if (pending < 0) throw new Error('Unpaired tool result in session surface');
    balanced.push(pending === 0);
  }
  while (keep > first && !balanced[keep]) keep -= 1;
  if (!balanced[first] || keep - first < 2) return null;
  return { start: nodes[first], end: nodes[keep - 1] };
}
