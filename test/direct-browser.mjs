// Rooftop Direct in real browsers, with Rooftop running on this machine:  node test/direct-browser.mjs
// Needs Playwright, like the other browser checks (ROOFTOP_PLAYWRIGHT, ROOFTOP_BROWSER_CHANNEL=chrome).
// Never presses "Start Rooftop Direct" (that would take this machine off its Wi-Fi); it uses "Use my own hotspot",
// which shows the same two-step codes and never switches a network on or off.
//   1. the host page offers Rooftop Direct next to Wi-Fi, and either a Start button or the reason it cannot, with steps
//   2. a hotspot typed in by hand gives step 1 (join the Wi-Fi: code, name, password) and step 2 (open Rooftop: code, PIN)
//   3. a phone still joins as before, cannot stop Rooftop Direct, and never sees the Wi-Fi password
//   4. the Direct view comes back after a reload; a too-short password is refused; Stop goes back to Wi-Fi
const { chromium } = await import(process.env.ROOFTOP_PLAYWRIGHT || 'playwright');
let failures = 0;
const check = (ok, what) => { console.log((ok ? 'ok    ' : 'FAIL  ') + what); if (!ok) failures++; };
const connect = async () => (await fetch('http://localhost:8080/api/connect')).json();
const post = (path, body = '') => fetch('http://localhost:8080' + path, { method: 'POST', body });

await post('/api/direct/stop'); // a clean start; never touches a hotspot the user made
const browser = await chromium.launch({ channel: process.env.ROOFTOP_BROWSER_CHANNEL, args: ['--proxy-server=direct://', '--proxy-bypass-list=*'] });
const errors = [];
async function open(url, name) {
  const ctx = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1280, height: 900 } });
  await ctx.addInitScript((n) => { if (n) localStorage.setItem('rooftop-name', n); }, name);
  const p = await ctx.newPage();
  p.on('pageerror', (e) => errors.push(`${name || 'host'}: ${e.message}`));
  await p.goto(url);
  const enter = p.locator('#introEnter');
  await enter.waitFor({ state: 'visible', timeout: 15000 }).catch(() => {});
  if (await enter.isVisible()) await enter.press('Enter');
  if (!name) await p.locator('#nameGate').waitFor({ state: 'visible', timeout: 3000 }).then(() => p.click('#nameGateSkip')).catch(() => {});
  return p;
}
const blank = (p, sel) => p.evaluate((s) => {
  const c = document.querySelector(s);
  const d = c.getContext('2d').getImageData(0, 0, c.width, c.height).data;
  let dark = 0;
  for (let i = 0; i < d.length; i += 4) if (d[i] < 60) dark++;
  return dark < 1000;
}, sel);

// 1. what this device can do
const A = await open('http://localhost:8080/', '');
await A.click('#modeDirect');
const before = (await connect()).direct;
const offered = before.canCreate ? await A.isVisible('#directStart') : await A.isVisible('#directGuide');
const explained = before.canCreate || ((await A.textContent('#directCannot')).trim() === before.reason
  && (await A.locator('#directSteps li').count()) >= 2);
check(['off'].includes(before.state) && offered && explained && await A.isHidden('#hostQrWrap'),
  `Rooftop Direct tab: ${before.canCreate ? 'a Start button (' + before.method + ')' : 'the reason (' + before.reason + ') and steps by hand'}, and the Wi-Fi code steps aside`);

// 2. a hotspot typed in by hand: the two steps
if (!(await A.locator('#directOwnBox').evaluate((d) => d.open))) await A.click('#directOwnBox summary');
await A.fill('#ownSsid', 'Asha phone');
await A.fill('#ownPass', 'kx7m-p2qa-9vte');
await A.click('#directOwnForm button[type=submit]');
await A.locator('#directOn').waitFor({ state: 'visible', timeout: 5000 });
const info = await connect();
check(info.direct.state === 'on' && info.direct.own && info.wifiQr && info.directQr && info.directUrl.includes('pin='),
  'the host gets a join code for the Wi-Fi and a Rooftop link on that network');
check((await A.textContent('#directSsid')) === 'Asha phone' && (await A.textContent('#directPass')) === 'kx7m-p2qa-9vte'
  && (await A.textContent('#directUrl')) === info.directUrl && (await A.textContent('#directPin')) === info.pin
  && !(await blank(A, '#wifiQr')) && !(await blank(A, '#directQr')),
  'step 1 shows the Wi-Fi code, name and password; step 2 the Rooftop code, link and PIN');
await A.click('#wifiQrWrap');
check(await A.isVisible('#sheet-qr') && (await A.textContent('#qr-title')).includes('Join the Wi-Fi'), 'a code opens large, labelled with its step');
await A.keyboard.press('Escape');

// 3. a phone joins as before
const B = await open(info.url, 'Phone B');
await B.waitForFunction(() => [...document.querySelectorAll('#sendTo option')].some((o) => o.textContent.includes('(host)')), null, { timeout: 20000 });
const phone = await B.evaluate(async () => ({
  stop: (await fetch(withPin('/api/direct/stop'), { method: 'POST' })).status,
  connect: (await fetch(withPin('/api/connect'))).status,
  state: await (await fetch(withPin('/api/state'))).text(),
}));
check(phone.stop === 404 && phone.connect === 404 && !phone.state.includes('kx7m-p2qa-9vte') && (await connect()).direct.state === 'on',
  'a phone joins as before, cannot stop Rooftop Direct, and never sees the Wi-Fi password');
await A.waitForFunction(() => /1 device joined/.test(document.querySelector('#directLive').textContent), null, { timeout: 12000 }).catch(() => {});
check(/1 device joined/.test(await A.textContent('#directLive')), `the host shows who joined: "${await A.textContent('#directLive')}"`);

// 4. reload, a bad password, stop
await A.reload();
const enter = A.locator('#introEnter');
await enter.waitFor({ state: 'visible', timeout: 15000 }).catch(() => {});
if (await enter.isVisible()) await enter.press('Enter');
await A.locator('#directOn').waitFor({ state: 'visible', timeout: 8000 }).catch(() => {});
check(await A.isVisible('#directOn') && (await A.getAttribute('#modeDirect', 'aria-selected')) === 'true', 'after a reload the page opens on Rooftop Direct while it is on');
const bad = await post('/api/direct/own', 'x\nshort');
check(bad.status === 400 && (await bad.text()).includes('8 to 63'), 'a Wi-Fi password under 8 characters is refused, with the rule');
await A.click('#directStop');
await A.locator('#directOn').waitFor({ state: 'hidden', timeout: 5000 });
await A.click('#modeWifi');
check((await connect()).direct.state === 'off' && await A.isVisible('#hostQrWrap') && (await A.textContent('#hostUrl')).startsWith('http'),
  'Stop leaves Rooftop Direct, and the Wi-Fi code is back as before');
check(errors.length === 0, 'no page errors ' + JSON.stringify(errors));
await browser.close();
console.log(failures ? `\n${failures} Rooftop Direct check(s) failed` : '\nall Rooftop Direct checks passed');
process.exit(failures ? 1 : 0);
