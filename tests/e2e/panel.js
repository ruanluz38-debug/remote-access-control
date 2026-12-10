// Teste ponta a ponta: abre o painel real num Chrome, pareia o celular (emulador),
// pede a tela, confirma que os quadros de vídeo chegam via WebRTC e encerra a sessão.
// Comunicação com o script do emulador por arquivos em $E2E_DIR.
const fs = require('fs');
const path = require('path');
const puppeteer = require('puppeteer');

const DIR = process.env.E2E_DIR;
const PANEL = process.env.PANEL_URL;
const PASS = process.env.ADMIN_PASSWORD;
const f = (n) => path.join(DIR, n);
const out = (n, v) => fs.writeFileSync(f(n), typeof v === 'string' ? v : JSON.stringify(v, null, 2));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFile(n, ms) { const end = Date.now() + ms; while (Date.now() < end) { if (fs.existsSync(f(n))) return fs.readFileSync(f(n), 'utf8').trim(); await sleep(500); } throw new Error('timeout esperando ' + n); }

(async () => {
  const browser = await puppeteer.launch({
    headless: true,
    args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns'],
  });
  const page = await browser.newPage();
  await page.setViewport({ width: 1280, height: 1400 });
  page.on('console', (m) => fs.appendFileSync(f('panel-console.txt'), m.type() + ' ' + m.text() + '\n'));
  const result = { steps: [] };
  const step = (s) => { result.steps.push(s); console.log('[painel]', s); out('panel-result.json', result); };
  try {
    await page.goto(PANEL, { waitUntil: 'networkidle0' });
    await page.type('#pwd', PASS);
    await page.click('#loginForm button');
    await page.waitForFunction(() => document.querySelector('#conn')?.classList.contains('on'), { timeout: 20000 });
    step('login ok');

    const code = await waitFile('paircode', 180000);
    await page.type('#code', code);
    await page.click('#pairForm button');
    await page.waitForFunction(() => document.querySelectorAll('#devices .dev').length > 0, { timeout: 20000 });
    step('pareado com código ' + code);

    await page.waitForFunction(() => { const b = document.querySelector('#scrStart'); return b && !b.disabled; }, { timeout: 20000 });
    await page.click('#scrStart');
    out('requested', '1');
    step('tela solicitada');

    await page.waitForFunction(() => (window.__racScreenStats?.decoded || 0) > 0 && document.querySelector('#scrVideo').videoWidth > 0, { timeout: 120000, polling: 500 });
    await sleep(6000); // deixa estabilizar para medir
    const info = await page.evaluate(() => ({
      stats: window.__racScreenStats,
      video: { w: document.querySelector('#scrVideo').videoWidth, h: document.querySelector('#scrVideo').videoHeight },
      ui: ['#scrName', '#scrState', '#scrConn', '#scrQual', '#scrRes', '#scrRate'].map((s) => document.querySelector(s).textContent),
    }));
    result.streaming = info;
    step('recebendo tela ao vivo: ' + JSON.stringify(info));
    await (await page.$('#screenSec')).screenshot({ path: f('painel-tela.png') });
    out('streaming', '1');

    // Ver se a imagem muda (atualização contínua): espera o emulador mexer na tela
    const d1 = info.stats.decoded;
    await waitFile('moved', 60000);
    await sleep(3000);
    const d2 = await page.evaluate(() => window.__racScreenStats.decoded);
    result.framesBeforeMove = d1; result.framesAfterMove = d2;
    if (!(d2 > d1)) throw new Error(`A imagem não foi atualizada após mexer na tela (${d1} -> ${d2})`);
    await (await page.$('#screenSec')).screenshot({ path: f('painel-tela-2.png') });
    step('continua recebendo: quadros decodificados = ' + d2);

    await page.click('#scrStop');
    await page.waitForFunction(() => !document.querySelector('#screenSec').classList.contains('on') && document.querySelector('#scrState').textContent === 'Inativa', { timeout: 20000 });
    step('sessão encerrada pelo painel');
    const hist = await page.evaluate(() => [...document.querySelectorAll('#hist tr')].slice(0, 8).map((tr) => tr.innerText.replace(/\t/g, ' | ')));
    result.history = hist;
    result.ok = true;
    step('OK');
  } catch (e) {
    result.ok = false; result.error = String(e);
    try { await page.screenshot({ path: f('painel-erro.png'), fullPage: true }); } catch {}
    console.error(e);
  }
  out('panel-result.json', result);
  out('panel-done', result.ok ? 'OK' : 'FAIL');
  await browser.close();
  process.exit(result.ok ? 0 : 1);
})();
