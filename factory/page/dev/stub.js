// Test stand-in for window.claude. Injected by shots.js; never part of the published page.
(() => {
  const S = window.__SCENE || {}, store = new Map(Object.entries(S.docs || {})), subs = new Set(), log = (window.__calls = []);
  const snap = (p) => ({ id: p.split('/').pop(), exists: store.has(p), data: () => store.get(p), metadata: { fromCache: false, hasPendingWrites: false } });
  const fire = () => subs.forEach((f) => f());
  const doc = (p) => ({ id: p.split('/').pop(), path: p, get: async () => snap(p),
    set: async (d) => { if (S.denyWrites) throw { code: 'invalid_argument' }; if (JSON.stringify(d).length > 262144) throw { code: 'invalid_argument' }; log.push(['set', p, d]); store.set(p, d); fire(); },
    onSnapshot(cb) { const f = () => cb(snap(p)); subs.add(f); setTimeout(f, 5); return () => subs.delete(f); } });
  const query = (c, o, n) => ({
    orderBy: (f, d) => query(c, [f, d], n), limit: (k) => query(c, o, k),
    doc: (id) => doc(c + '/' + (id || 'new' + Math.random().toString(36).slice(2, 9))),
    onSnapshot(cb) {
      const f = () => { let ds = [...store.keys()].filter((k) => k.startsWith(c + '/')).map(snap);
        if (o) ds.sort((a, b) => (String(a.data()[o[0]]) < String(b.data()[o[0]]) ? -1 : 1) * (o[1] === 'desc' ? -1 : 1));
        if (n) ds = ds.slice(0, n); cb({ docs: ds, size: ds.length, empty: !ds.length, metadata: { fromCache: false } }); };
      subs.add(f); setTimeout(f, 5); return () => subs.delete(f); } });
  const caps = {
    db: { doc, collection: (c) => query(c) },
    comments: { canSendToClaude: async () => S.can || 'available', anchorFor: async () => ({ path: 'x', x: 0, y: 0 }),
      sendToClaude: async (t) => { log.push(['sendToClaude', t]); if (S.sendError) throw { code: S.sendError }; return { threadId: 't', commentId: 'c' }; } },
    downloads: { save: async ({ filename, data }) => { const b = new Uint8Array(await data.arrayBuffer()); log.push(['save', filename, Array.from(b)]); return { status: 'saved' }; } },
    user: { isOwner: async () => S.owner !== false } };
  window.__put = (p, d) => { store.set(p, d); fire(); };
  window.claude = { use: async (n) => ((S.missing || []).includes(n) ? null : caps[n] || null) };
})();
