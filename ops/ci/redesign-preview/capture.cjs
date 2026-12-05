const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs/promises');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { chromium } = require('playwright-core');

const [revision, origin, output] = process.argv.slice(2);
const route = '/demo#budget';
const devices = [
    { name: 'desktop', width: 1440, height: 900, mobile: false },
    { name: 'phone', width: 390, height: 844, mobile: true },
];

async function checkFixture(page) {
    assert.equal(await page.locator('html').getAttribute('lang'), 'ru');
    assert.equal(await page.locator('#budget h2').innerText(), 'Бюджет · Март 2027');
    const row = page.getByRole('row').filter({ has: page.getByRole('rowheader', { name: 'Продукты', exact: true }) });
    const amounts = await row.getByRole('cell').allTextContents();
    assert.deepEqual(amounts.map(text => text.replace(/\s/g, '')), ['18000₽', '16500₽']);
    assert.equal(await page.locator('main form').count(), 0);
}

async function exportPreview(page) {
    const links = await page.locator('link[rel="stylesheet"]').evaluateAll(nodes => nodes.map(node => node.href));
    assert.equal(links.length, 1, 'Update the export for any new app stylesheets');
    assert.equal(new URL(links[0]).origin, origin);
    const css = await page.request.get(links[0]);
    assert.equal(css.status(), 200);
    const html = await page.evaluate(styles => {
        const copy = document.documentElement.cloneNode(true);
        const style = document.createElement('style');
        style.textContent = styles;
        copy.querySelector('link[rel="stylesheet"]').replaceWith(style);
        for (const element of copy.querySelectorAll('script, input[type="hidden"], meta[name^="_csrf"]')) element.remove();
        const policy = document.createElement('meta');
        policy.httpEquiv = 'Content-Security-Policy';
        policy.content = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; form-action 'none'; base-uri 'none'";
        copy.querySelector('head').prepend(policy);
        return '<!doctype html>\n' + copy.outerHTML;
    }, await css.text());
    await fs.writeFile(path.join(output, 'budget.html'), html);
}

async function capture() {
    const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
    const evidence = [];
    try {
        for (const device of devices) {
            const context = await browser.newContext({
                locale: 'ru-RU',
                viewport: { width: device.width, height: device.height },
                isMobile: device.mobile,
                hasTouch: device.mobile,
                deviceScaleFactor: 1,
            });
            const page = await context.newPage();
            const response = await page.goto(origin + route, { waitUntil: 'networkidle' });
            assert.equal(response.status(), 200);
            assert.equal(page.url(), origin + route);
            await checkFixture(page);
            const filename = device.name + '.png';
            const live = await page.screenshot({ path: path.join(output, filename), animations: 'disabled' });
            if (!device.mobile) await exportPreview(page);

            const offline = await context.newPage();
            await context.setOffline(true);
            await offline.goto(pathToFileURL(path.join(output, 'budget.html')).href + '#budget');
            await checkFixture(offline);
            const snapshot = await offline.screenshot({ animations: 'disabled' });
            assert.ok(live.equals(snapshot), 'Offline #budget must match the live ' + device.name + ' capture');
            evidence.push({ filename, width: device.width, height: device.height,
                sha256: crypto.createHash('sha256').update(live).digest('hex') });
            await context.close();
        }
        const manifest = { revision, route, fixture: 'March 2027, ru-RU, synthetic guest Budget',
            groceries: { plannedRub: 18000, actualRub: 16500 }, browser: browser.version(),
            startedAt: process.env.PREVIEW_STARTED_AT, capturedAt: new Date().toISOString(),
            offlinePreview: 'budget.html#budget', offlinePixelMatch: true, captures: evidence };
        await fs.writeFile(path.join(output, 'manifest.json'), JSON.stringify(manifest, null, 2) + '\n');
    } finally {
        await browser.close();
    }
}
capture().catch(error => { console.error(error); process.exitCode = 1; });
