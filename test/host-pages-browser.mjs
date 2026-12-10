// This PC's own Rooftop page open twice at once, against a running Rooftop:
//   node test/host-pages-browser.mjs
// A phone sends a file to the PC each time. The PC must save it exactly once, and neither page may show an error:
//   1. two tabs of one browser (same key): they take turns, so only one saves it;
//   2. two different browsers (different keys): the one opened last holds the PC's key and saves it, the other stays quiet;
//   3. the browser holding the key has no Rooftop page open: the other one says the file waits there, and it arrives
//      once Rooftop is opened in that browser again.
import { writeFileSync, mkdtempSync } from 'fs';
import { join } from 'path';
import { tmpdir } from 'os';
import { randomBytes } from 'crypto';

const { chromium } = await import(process.env.ROOFTOP_PLAYWRIGHT || 'playwright');
let failures = 0;
const check = (ok, what) => { console.log((ok ? 'ok    ' : 'FAIL  ') + what); if (!ok) failures++; };
const B = 'http://localhost:8080';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const api = async (path) => (await fetch(B + path)).json();
const connect = await api('/api/connect');
const work = mkdtempSync(join(tmpdir(), 'rooftop-hosts-'));

const browser = await chromium.launch({ args: ['--proxy-server=direct://', '--proxy-bypass-list=*'] });
const errors = [], toasts = [];
const newBrowser = () => browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1280, height: 860 } });
async function page(url, who, ctx) {
  ctx ??= await newBrowser();
  await ctx.addInitScript((n) => {
    if (n) localStorage.setItem('rooftop-name', n);
    const m = window.matchMedia.bind(window);
    window.matchMedia = (q) => (q.includes('reduced-motion') ? { matches: true, addEventListener() {}, addListener() {} } : m(q));
  }, who);
  const p = await ctx.newPage();
  p.on('pageerror', (e) => errors.push(`${who || 'host'}: ${e.message}`));
  await p.exposeFunction('__toast', (t) => toasts.push(t)).catch(() => {}); // once per browser
  await p.addInitScript(() => new MutationObserver((ms) => {
    for (const m of ms) for (const n of m.addedNodes) if (/could not be opened|is waiting for the Rooftop page/.test(n.textContent || '')) window.__toast(n.textContent);
  }).observe(document, { childList: true, subtree: true }));
  await p.goto(url);
  if (!who) await p.locator('#nameGate').waitFor({ state: 'visible', timeout: 4000 }).then(() => p.click('#nameGateSkip')).catch(() => {});
  return p;
}
const copies = async (name) => (await api('/api/state')).files.filter((f) => f.name.replace(/ \(\d+\)(\.[^.]*)?$/, '$1') === name).length;

async function send(label) {
  const name = `to-the-pc-${label}-${Date.now()}.bin`;
  writeFileSync(join(work, name), randomBytes(512 * 1024 + 7));
  const phone = await page(connect.url, 'Sending phone');
  await phone.waitForFunction(() => [...document.querySelectorAll('#sendTo option')].some((o) => o.textContent.includes('(host)') && !o.disabled), null, { timeout: 20000 });
  await phone.selectOption('#sendTo', await phone.$eval('#sendTo', (s) => [...s.options].find((o) => o.textContent.includes('(host)')).value));
  await phone.setInputFiles('#picker', join(work, name));
  return { name, phone };
}
async function arrives(name, ms = 30000) {
  for (let t = 0; t < ms; t += 500) { if (await copies(name)) break; await sleep(500); }
  await sleep(4000); // time for a second copy, if one would come
  return copies(name);
}

// 1. two tabs of one browser
{
  toasts.length = 0;
  const one = await page(B + '/', '');
  const two = await page(B + '/', '', one.context());
  const { name, phone } = await send('tabs');
  const n = await arrives(name);
  check(n === 1, `two tabs of one browser: the PC saved the file once (copies: ${n})`);
  check(toasts.length === 0, 'two tabs of one browser: no error on either tab' + (toasts.length ? ': ' + toasts.join(' | ') : ''));
  await Promise.all([one.context().close(), phone.context().close()]);
  void two;
}

// 2. two different browsers: the second one opened holds the PC's key
const first = await page(B + '/', '');
await first.waitForFunction(() => fetch('/api/state').then((r) => r.json()).then((s) => !!s.youKey), null, { timeout: 20000, polling: 500 });
const firstKey = (await api('/api/state')).youKey;
const secondBrowser = await newBrowser();
let second = await page(B + '/', '', secondBrowser);
for (let t = 0; t < 20000 && (await api('/api/state')).youKey === firstKey; t += 500) await sleep(500);
check((await api('/api/state')).youKey !== firstKey, 'the browser opened last holds the PC\'s key');
{
  toasts.length = 0;
  const { name, phone } = await send('browsers');
  const n = await arrives(name);
  check(n === 1, `two browsers: the PC saved the file once (copies: ${n})`);
  check(toasts.length === 0, 'two browsers: no error on the browser without the key' + (toasts.length ? ': ' + toasts.join(' | ') : ''));
  await phone.context().close();
}

// 3. the browser holding the key has no Rooftop page open
{
  await second.close();
  toasts.length = 0;
  const { name, phone } = await send('waiting');
  for (let t = 0; t < 30000 && !toasts.length; t += 500) await sleep(500);
  check(toasts.some((t) => t.includes('is waiting for the Rooftop page in your other browser')), 'the other browser says the file waits for the browser that holds the key');
  check(!toasts.some((t) => t.includes('could not be opened')), 'and shows no error' + (toasts.length ? ': ' + toasts.join(' | ') : ''));
  check(await copies(name) === 0, 'nothing is saved while it waits');
  second = await page(B + '/', '', secondBrowser); // Rooftop opened again in that browser: it has the key and receives the file
  const n = await arrives(name);
  check(n === 1, `opening Rooftop in that browser again saves it once (copies: ${n})`);
  await phone.context().close();
}

check(errors.length === 0, 'no page errors' + (errors.length ? ': ' + errors.join(' | ') : ''));
await browser.close();
console.log(failures ? `${failures} check(s) failed` : 'all host-pages checks passed');
process.exit(failures ? 1 : 0);
