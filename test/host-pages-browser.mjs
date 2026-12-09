// Two pages of this PC's own Rooftop open at once (two tabs, or a tab and the app window), against a running Rooftop:
//   node test/host-pages-browser.mjs
// A phone sends one file to the PC. Both host pages see it, but the PC must save it exactly once: one file in the
// inbox, one billboard, and no "could not be opened" error on the page that lost the race.
import { writeFileSync, mkdtempSync } from 'fs';
import { join } from 'path';
import { tmpdir } from 'os';
import { randomBytes } from 'crypto';

const { chromium } = await import(process.env.ROOFTOP_PLAYWRIGHT || 'playwright');
let failures = 0;
const check = (ok, what) => { console.log((ok ? 'ok    ' : 'FAIL  ') + what); if (!ok) failures++; };
const B = 'http://localhost:8080';
const connect = await (await fetch(B + '/api/connect')).json();
const work = mkdtempSync(join(tmpdir(), 'rooftop-hosts-'));
const name = `to-the-pc-once-${Date.now()}.bin`;
writeFileSync(join(work, name), randomBytes(1024 * 1024 + 7));

const browser = await chromium.launch({ args: ['--proxy-server=direct://', '--proxy-bypass-list=*'] });
const errors = [], toasts = [];
async function page(url, who, ctx) {
  ctx ??= await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1280, height: 860 } });
  await ctx.addInitScript((n) => {
    if (n) localStorage.setItem('rooftop-name', n);
    const m = window.matchMedia.bind(window);
    window.matchMedia = (q) => (q.includes('reduced-motion') ? { matches: true, addEventListener() {}, addListener() {} } : m(q));
  }, who);
  const p = await ctx.newPage();
  p.on('pageerror', (e) => errors.push(`${who || 'host'}: ${e.message}`));
  await p.exposeFunction('__toast', (t) => toasts.push(`${who || 'host'}: ${t}`));
  await p.addInitScript(() => new MutationObserver((ms) => { for (const m of ms) for (const n of m.addedNodes) if (n.textContent?.includes('could not be opened')) window.__toast(n.textContent); })
    .observe(document, { childList: true, subtree: true, characterData: true }));
  await p.goto(url);
  if (!who) await p.locator('#nameGate').waitFor({ state: 'visible', timeout: 4000 }).then(() => p.click('#nameGateSkip')).catch(() => {});
  return p;
}
const host1 = await page(B + '/', '');
const host2 = await page(B + '/', '', host1.context()); // a second tab of the same browser: same key, same storage
const phone = await page(connect.url, 'Sending phone');
await phone.waitForFunction(() => [...document.querySelectorAll('#sendTo option')].some((o) => o.textContent.includes('(host)') && !o.disabled), null, { timeout: 20000 });
const toHost = await phone.$eval('#sendTo', (s) => [...s.options].find((o) => o.textContent.includes('(host)')).value);
await phone.selectOption('#sendTo', toHost);
await phone.setInputFiles('#picker', join(work, name));

const copies = async () => (await (await fetch(B + '/api/state')).json()).files.filter((f) => f.name.replace(/ \(\d+\)(\.[^.]*)?$/, '$1') === name).length;
let n = 0;
for (let i = 0; i < 60 && n === 0; i++) { await new Promise((r) => setTimeout(r, 500)); n = await copies(); }
await new Promise((r) => setTimeout(r, 4000)); // give the other host page time to make a second copy, if it would
n = await copies();
check(n === 1, `the PC saved the file once with two of its pages open (copies: ${n})`);
check(toasts.length === 0, 'no "could not be opened" error on either host page' + (toasts.length ? ': ' + toasts.join(' | ') : ''));
check(errors.length === 0, 'no page errors' + (errors.length ? ': ' + errors.join(' | ') : ''));
await browser.close();
console.log(failures ? `${failures} check(s) failed` : 'all host-pages checks passed');
process.exit(failures ? 1 : 0);
