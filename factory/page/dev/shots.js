// node shots.js <output dir>  Renders index.html against stub.js and checks behaviour.
const { chromium } = require('playwright'), fs = require('fs'), path = require('path'), { execFileSync } = require('child_process'), assert = require('assert');
const out = process.argv[2]; fs.mkdirSync(out, { recursive: true });
const ago = (m) => new Date(Date.now() - m * 6e4).toISOString();
const N = [['Data types',[]],['Storage file',[0]],['Date parsing',[0]],['Money format',[0]],['Error messages',[0]],['Clock',[0]],
 ['Add client',[1,4]],['Edit client',[1,4]],['Client search',[1]],['Start timer',[1,5]],['Stop timer',[1,5]],['Manual entry',[1,2]],['Hourly rates',[1,3]],['Rounding rules',[3]],['Tags',[1]],
 ['Invoice numbers',[6,12]],['Invoice lines',[9,10,11,12,13]],['Tax',[3,13]],['Discounts',[3]],
 ['Invoice text',[15,16,17,18]],['CSV export',[16]],['Weekly report',[16,14]],['Command line',[7,8,19,20,21]],['Help text and packaging',[22]]];
const mk = (f) => N.map(([title, d], i) => ({ id: 'p' + (i + 1), title, issueId: 'x' + i, status: 'TODO', deps: d.map((x) => 'p' + (x + 1)), owns: ['tally/' + title.toLowerCase().replace(/ /g, '_') + '.py'], attempts: 1, costUsd: 0, agentState: 'waiting', note: '', ...f(i) }));
const contracts = [{ path: 'contracts/types.md', text: '# Records\n\nClient: id, name, rate_cents\nEntry: id, client_id, start, minutes, tag\n\nMoney is always whole cents.' }, { path: 'contracts/cli.md', text: 'tally add-client NAME --rate 95.00\nExit code 0 on success, 2 on bad input.' }, { path: 'contracts/storage.md', text: 'load(path) -> Book\nsave(path, book) -> None  # atomic' }];
const cases = (bad) => Array.from({ length: 31 }, (_, i) => ({ name: ['adds a client','rejects a bad rate','rounds to 15 minutes','exports CSV'][i % 4] + ' ' + (i + 1), status: bad.includes(i) ? 'failed' : 'passed', detail: bad.includes(i) ? 'expected: 142.50\nactual:   142.49' : '' }));
const base = { brief: 'A time and invoice tool for a two-person studio.', model: 'opus', budgetUsd: 15, agentsMax: 50, agentsPeak: 11, contracts };
const mid = { ...base, runId: 'r2', title: 'Studio time and invoices', phase: 'building', startedAt: ago(23), updatedAt: ago(0.3), spentUsd: 6.42,
  parts: mk((i) => i < 9 ? { agentState: 'done', status: 'DONE', costUsd: 0.21 + i * 0.03 } : i === 13 ? { agentState: 'joining', costUsd: 0.3 } : i === 14 ? { agentState: 'failed', attempts: 3, costUsd: 0.6, note: 'Tests still fail after three tries: tags with spaces are split.' } : i < 13 || i === 18 ? { agentState: 'working', status: 'IN_PROGRESS', attempts: i === 11 ? 2 : 1, costUsd: 0.14, note: i === 11 ? 'Fixing entries that cross midnight' : '' } : {}),
  tests: { total: 31, passed: 9, cases: cases([]).map((c, i) => i < 9 ? c : { ...c, status: 'pending' }) }, join: { ok: 9, conflicts: 0, rejectedEdits: 1 }, result: null,
  events: [{ t: ago(22), kind: 'contracts', text: 'Three contracts written.' }, { t: ago(20), kind: 'plan', text: 'Plan ready: 24 parts.' }, { t: ago(2), kind: 'join', text: 'Joined "Client search". 9 of 31 tests pass.' }] };
const prog = [{ path: 'README.md', text: '# Rota\n\nPlans a weekly on-call rota.\n' }, { path: 'rota/cli.py', text: '#!/usr/bin/env python3\nprint("héllo <b>x</b>")\n' }];
const fin = { ...base, runId: 'r1', title: 'On-call rota', phase: 'done', startedAt: ago(300), updatedAt: ago(262), finishedAt: ago(262), spentUsd: 3.87, budgetUsd: 5, parts: mk((i) => ({ agentState: 'done', status: 'DONE', costUsd: 0.11 })).slice(0, 12), tests: { total: 31, passed: 31, cases: cases([]) },
  result: { solved: true, runCommand: 'python3 -m rota.cli --help', files: prog.map((f) => ({ path: f.path, bytes: Buffer.byteLength(f.text) })) }, events: [{ t: ago(262), kind: 'done', text: 'All 31 tests pass in a fresh container.' }] };
const bad = { ...mid, runId: 'r3', title: '<img src=x onerror=window.__xss=1> CSV cleaner', phase: 'failed', startedAt: ago(90), updatedAt: ago(61), finishedAt: ago(61), spentUsd: 5, budgetUsd: 5, tests: { total: 31, passed: 22, cases: cases([3, 8, 17, 21, 22, 23, 24, 25, 26]) }, events: [{ t: ago(61), kind: 'fail', text: 'The budget is used up with 9 tests still failing.' }] };
const page0 = { 'page/requests': { items: [{ id: 'limit', title: 'Set a limit for the first large test run', why: 'The next step runs 40 programs from the development set.', need: 'The most this run may spend.', state: 'open', choices: ['$50', '$150', 'Not yet'] }, { id: 'lang', title: 'Which language should small programs use?', why: 'Briefs that name no language need a default.', need: 'One language.', state: 'open' }] },
  'page/progress': { updatedAt: ago(30), headline: 'The first version builds small programs end to end.', targets: [{ name: 'Held-out ProgramBench programs fully solved', target: 60, baseline: 19, now: null, note: 'Best public result: 19%.' }, { name: 'Agent team against one agent on CooperBench, at the same spend', target: 'The team solves more', baseline: null, now: null, note: '' }], log: [{ at: ago(30), text: 'Joining parts now runs the tests after each part.' }] } };
const files = { 'files/r1': { files: prog } };
const wide50 = { ...mid, runId: 'r9', title: 'Fifty parts', parts: Array.from({ length: 50 }, (_, i) => ({ id: 'q' + i, title: 'Part number ' + (i + 1) + (i % 7 ? '' : ' with a rather long descriptive name'), deps: i ? i < 38 ? ['q0'] : i < 49 ? ['q' + (i - 20), 'q' + (i - 30)] : ['q40', 'q45'] : [], agentState: ['done', 'working', 'waiting'][i ? 1 + (i > 37) : 0], attempts: 1, costUsd: .1, owns: [] })) };
const scenes = { empty: {}, mid: { docs: { ...page0, ...files, 'runs/r2': mid, 'runs/r1': fin } }, finished: { docs: { ...files, 'runs/r1': fin } }, failed: { docs: { 'runs/r3': bad } }, fifty: { docs: { 'runs/r9': wide50 } },
  waiting: { docs: { 'briefs/b1': { title: 'Stock counter', text: 'Counts stock', budgetUsd: 5, createdAt: ago(3), status: 'sent' } } } };
(async () => {
  const b = await chromium.launch(); const errs = [];
  const open = async (scene, w, scheme, extra = {}) => { const p = await b.newPage({ viewport: { width: w, height: 900 }, colorScheme: scheme });
    p.on('pageerror', (e) => errs.push(String(e))); await p.route(/^https?:/, (r) => r.abort());
    await p.addInitScript((s) => { window.__SCENE = s; }, { ...scenes[scene], ...extra }); await p.addInitScript({ path: path.join(__dirname, 'stub.js') });
    await p.goto('file://' + path.join(__dirname, '..', 'index.html')); await p.waitForTimeout(350); return p; };
  for (const s of Object.keys(scenes)) for (const [w, c] of [[1280, 'light'], [1280, 'dark'], [720, 'dark'], [360, 'light']]) {
    const p = await open(s, w, c); const over = await p.evaluate(() => document.documentElement.scrollWidth - innerWidth); assert(over <= 0, `${s} ${w} overflows by ${over}`);
    await p.screenshot({ path: `${out}/${s}-${w}-${c}.png`, fullPage: true }); await p.close(); }
  // selecting a part, live patch keeps focus and typed text
  let p = await open('mid', 1280, 'light'); await p.click('.node:has-text("Invoice lines")'); await p.fill('#req-lang', 'Python');
  await p.evaluate((r) => window.__put('runs/r2', r), { ...mid, parts: mid.parts.map((x) => ({ ...x, agentState: 'done' })), phase: 'joining' });
  assert.equal(await p.evaluate(() => document.activeElement.id), 'req-lang'); assert.equal(await p.textContent('#wBig'), '24 of 24');
  await p.locator('#planScroll').scrollIntoViewIfNeeded(); await p.screenshot({ path: out + '/selected.png' });
  await p.click('#reqs form:nth-child(2) button'); await p.waitForTimeout(100);
  let calls = await p.evaluate(() => window.__calls); assert.equal(calls[0][1], 'answers/lang'); assert.equal(calls[1][0], 'sendToClaude');
  // submit: accepted
  p = await open('empty', 1280, 'dark'); await p.click('#useExample'); await p.click('#send'); await p.waitForTimeout(150);
  calls = await p.evaluate(() => window.__calls); assert.equal(calls[0][2].status, 'sent'); assert.equal(calls[0][2].budgetUsd, 5); assert(calls[1][1].text.includes(calls[0][1])); console.log(calls[1][1].text);
  await p.screenshot({ path: out + '/sent.png' });
  // submit: every refusal leaves the message to paste
  for (const x of [{ can: 'no_session' }, { sendError: 'consent_required' }, { missing: ['comments'] }]) { p = await open('empty', 1280, 'dark', x); await p.click('#useExample'); await p.click('#send'); await p.waitForTimeout(150); assert(await p.isVisible('#wCopy') && await p.isVisible('#fCopy')); console.log(await p.textContent('#formMsg')); }
  await p.screenshot({ path: out + '/refused.png' });
  p = await open('empty', 1280, 'dark', { denyWrites: true }); await p.click('#useExample'); await p.click('#send'); await p.waitForTimeout(100); assert((await p.inputValue('#briefText')).length > 100);
  p = await open('empty', 1280, 'dark', { owner: false }); assert(await p.isDisabled('#send'));
  p = await open('empty', 1280, 'dark', { missing: ['db'] }); assert((await p.textContent('#conn')).includes('not available'));
  // zip opens with a real unzip, with an incomplete-files warning when sizes differ
  p = await open('finished', 1280, 'light'); await p.click('#zip'); await p.waitForTimeout(100); calls = await p.evaluate(() => window.__calls);
  fs.writeFileSync(out + '/p.zip', Buffer.from(calls[0][2])); console.log(calls[0][1], execFileSync('python3', ['-I', '-c', 'import sys,zipfile;z=zipfile.ZipFile(sys.argv[1]);assert z.testzip() is None;print(z.namelist(),z.read(z.namelist()[1]).decode())', out + '/p.zip']).toString());
  await p.evaluate(() => window.__put('files/r1', { files: [{ path: 'README.md', text: 'x' }] })); assert((await p.textContent('#fiMsg')).includes('incomplete'));
  p = await open('failed', 1280, 'light'); assert.equal(await p.evaluate(() => window.__xss), undefined);
  assert.deepEqual(errs, []); await b.close(); console.log('ok');
})().catch((e) => { console.error(e); process.exit(1); });
