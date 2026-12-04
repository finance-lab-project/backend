const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { promisify } = require('node:util');
const execFile = promisify(require('node:child_process').execFile);
const { chromium } = require('playwright-core');

async function listen(server) {
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    return server.address().port;
}

test('anonymous status shows only public observations, release evidence and stale input', async t => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'public-status-'));
    t.after(() => fs.rm(dir, {recursive: true, force: true}));
    const receipts = path.join(dir, 'private.json');
    const output = path.join(dir, 'index.html');
    const privateValue = 'synthetic-private-marker';
    await fs.writeFile(receipts, JSON.stringify([
        {version: 'v0.0.1', date: '2026-01-01'},
        {version: 'v0.0.2', date: '2026-01-02', logs: privateValue}
    ]));
    let code = 200;
    const upstream = http.createServer((req, res) => {
        res.writeHead(req.url === '/login' ? code : 404);
        res.end(privateValue);
    });
    const port = await listen(upstream);
    t.after(() => upstream.close());
    const generate = () => execFile('python3', ['ops/monitoring/public_status.py',
        '--port', String(port), '--releases', receipts, '--output', output]);
    await generate();
    const site = http.createServer(async (req, res) => {
        if (req.url !== '/status/') { res.writeHead(404); res.end(); return; }
        res.writeHead(200, {'Content-Type': 'text/html', 'Cache-Control': 'no-store'});
        res.end(await fs.readFile(output));
    });
    const origin = 'http://127.0.0.1:' + await listen(site);
    t.after(() => site.close());
    const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, headless: true});
    t.after(() => browser.close());
    const page = await browser.newPage();
    const requests = [];
    page.on('request', request => requests.push(request.url()));
    await page.clock.install();
    const response = await page.goto(origin + '/status/');
    assert.equal(response.status(), 200);
    assert.ok(!(await response.text()).includes(privateValue));
    assert.equal(await page.locator('#status').textContent(), 'Current · Available');
    assert.match(await page.locator('dd').nth(2).textContent(), /^\d+ ms$/);
    assert.equal(await page.locator('dd').last().textContent(), 'v0.0.2');
    assert.deepEqual(await page.locator('li a').allTextContents(), ['v0.0.2', 'v0.0.1']);
    assert.equal(await page.locator('li a').first().getAttribute('href'),
        'https://github.com/finance-lab-project/finance-lab/releases/tag/v0.0.2');
    code = 503;
    await generate();
    await page.clock.setSystemTime(new Date());
    await page.reload();
    assert.equal(await page.locator('#status').textContent(), 'Current · Unavailable');
    await page.clock.fastForward(181000);
    assert.match(await page.locator('#status').textContent(), /Stale/);
    assert.ok(requests.every(url => url === origin + '/status/'));
});
