window.__ModuleLoader__.load({
  id: '@local/dsh-session-auto-compact',
  factory(require) {
    const React = require('react');
    const h = React.createElement;
    const ns = 'local-auto-compact-100';
    const dictionaries = {
      en: {
        title: 'Auto compaction', progress: '{steps}/{threshold} steps',
        compacting: 'Compacting…', failed: 'Compaction failed', pending: 'Ready to compact',
        description: '{steps} completed model outputs since the last successful compaction. At {threshold}, older context is compacted before the next model step; at least {retain} recent steps are preserved. {count} successful compactions.',
        retry: 'Retry after {steps} more completed steps.',
        ready: 'Threshold reached. Compaction runs before the next model step when a safe range is available.',
        cost: 'Summarization uses an additional model request. Expand this status for details.',
      },
      zh: {
        title: '自动压缩', progress: '{steps}/{threshold} 步',
        compacting: '正在压缩…', failed: '压缩失败', pending: '等待下一步压缩',
        description: '距上次成功压缩已完成 {steps} 个模型输出。达到 {threshold} 步后，在下一模型步骤开始前压缩旧上下文，保留最近至少 {retain} 步。已成功压缩 {count} 次。',
        retry: '再完成 {steps} 步后自动重试。',
        ready: '已达到阈值，将在下一模型步骤开始前压缩；暂无安全范围时顺延。',
        cost: '生成摘要会额外调用模型。展开此状态条可查看详情。',
      },
    };
    return {
      inject: ['slots', 'locale'],
      apply(ctx) {
        for (const [locale, dictionary] of Object.entries(dictionaries)) {
          ctx.effect(() => ctx.locale.register(ns, locale, dictionary));
        }
        const t = ctx.locale.bind(ns);
        const subscribe = fn => ctx.locale.subscribe(fn);
        const snapshot = () => ctx.locale.getSnapshot();
        function Counter({ useProjection }) {
          React.useSyncExternalStore(subscribe, snapshot, snapshot);
          const value = useProjection('localAutoCompact100');
          if (value === undefined) return null;
          const active = value.active !== null;
          const failed = value.error !== null;
          const due = value.steps >= value.threshold;
          const reading = t('progress', { steps: value.steps, threshold: value.threshold });
          const status = active ? t('compacting') : failed ? t('failed') : due ? t('pending') : null;
          const ratio = Math.min(value.steps / value.threshold, 1);
          return h('details', { className: 'dsh-ac100', 'data-state': active ? 'active' : failed ? 'error' : 'ready' },
            h('style', null, `
              .dsh-ac100{box-sizing:border-box;width:100%;min-width:0;margin:0 0 6px;border:1px solid var(--dsw-alias-border-l1);border-radius:8px;background:var(--dsw-alias-bg-layer-1);color:var(--dsw-alias-label-secondary);font:inherit;font-size:13px;line-height:20px}
              .dsh-ac100>summary{display:flex;align-items:center;flex-wrap:wrap;gap:4px 8px;padding:7px 10px;cursor:pointer;list-style:none;border-radius:7px}
              .dsh-ac100>summary::-webkit-details-marker{display:none}
              .dsh-ac100>summary:focus-visible{outline:2px solid var(--dsw-alias-brand-primary);outline-offset:2px}
              .dsh-ac100-title{color:var(--dsw-alias-label-primary);flex:1 1 auto}
              .dsh-ac100-reading{font-variant-numeric:tabular-nums;white-space:nowrap}
              .dsh-ac100-status{font-size:12px;color:var(--dsw-alias-brand-primary)}
              .dsh-ac100[data-state="error"] .dsh-ac100-status{color:var(--dsw-alias-state-error-primary)}
              .dsh-ac100-content{padding:0 10px 9px;font-size:12px;line-height:19px;overflow-wrap:anywhere}
              .dsh-ac100-content p{margin:4px 0 0}
              .dsh-ac100-error{color:var(--dsw-alias-state-error-primary);white-space:pre-wrap}
              .dsh-ac100-chevron{flex:none;transition:transform .12s}
              .dsh-ac100[open] .dsh-ac100-chevron{transform:rotate(90deg)}
              @media(prefers-reduced-motion:reduce){.dsh-ac100-chevron{transition:none}}
            `),
            h('summary', null,
              h('svg', { width: 14, height: 14, viewBox: '0 0 12 12', 'aria-hidden': true },
                h('circle', { cx: 6, cy: 6, r: 4.5, fill: 'none', stroke: 'var(--dsw-alias-border-l2)', strokeWidth: 1.5 }),
                h('circle', { cx: 6, cy: 6, r: 4.5, fill: 'none', stroke: 'currentColor', strokeWidth: 1.5,
                  strokeDasharray: `${ratio * 28.274} 28.274`, transform: 'rotate(-90 6 6)' })),
              h('span', { className: 'dsh-ac100-title' }, t('title')),
              status && h('span', { className: 'dsh-ac100-status', role: 'status' }, status),
              h('span', { className: 'dsh-ac100-reading' }, reading),
              h('svg', { className: 'dsh-ac100-chevron', width: 12, height: 12, viewBox: '0 0 12 12', 'aria-hidden': true },
                h('path', { d: 'm4.5 3 3 3-3 3', fill: 'none', stroke: 'currentColor', strokeWidth: 1.5 }))),
            h('div', { className: 'dsh-ac100-content' },
              h('p', null, t('description', {
                steps: value.steps, threshold: value.threshold, retain: value.retainSteps, count: value.compactions,
              })),
              failed && h('p', null, t('retry', { steps: value.retryIn })),
              failed && h('p', { className: 'dsh-ac100-error' }, value.error),
              !failed && due && h('p', null, t('ready')),
              h('p', null, t('cost'))));
        }
        ctx.slots.inject('conversation.input.dock', () => ctx.slots.register({
          name: 'conversation.input.dock', id: 'local-auto-compact-100', order: 20,
          label: () => t('title'),
        }, Counter));
      },
    };
  },
});
