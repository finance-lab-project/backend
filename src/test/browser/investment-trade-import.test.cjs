const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

test('imported equity trades are matched and deduplicated before holdings are calculated', async t => {
    const page = await demoPage(t);
    await signIn(page);

    async function openNewLedger() {
        const name = 'Synthetic trade import ' + randomUUID();
        await page.goto('/investments/2026-11');
        const create = page.locator('#add-investment-account');
        await create.locator('[name="name"]').fill(name);
        await create.locator('button[type="submit"]').click();
        await page.locator('.investment-account').filter({ hasText: name })
            .locator('[data-investment-ledger]').click();
    }

    const section = page.locator('section[aria-labelledby="trade-import"]');
    async function submit(columns, status) {
        const source = columns.join('\t');
        await section.locator('[name="row"]').fill(source);
        const response = page.waitForResponse(res =>
            res.request().method() === 'POST' && res.url().endsWith('/ledger/import'));
        await Promise.all([
            page.waitForNavigation(),
            section.locator('button[type="submit"]').click(),
        ]);
        assert.equal((await response).status(), 302);
        const newest = section.locator('[data-import-status]').first();
        assert.equal(await newest.getAttribute('data-import-status'), status);
        assert.equal(await newest.locator('pre').textContent(), source);
        assert.ok(await newest.locator('strong').innerText());
    }

    async function checkHolding(units) {
        const holdings = page.locator('#portfolio-holdings + ul li');
        await holdings.first().waitFor();
        assert.equal(await holdings.count(), 1);
        assert.equal(await holdings.locator('strong').innerText(), 'XX0000000017');
        assert.match(await holdings.innerText(), new RegExp('Количество: ' + units + '(?:\\s|$)'));
    }

    const buy = ['buy-1', '2026-10-10', 'BUY', 'XX0000000017', '2', '100', 'RUB'];
    const sell = ['sell-1', '2026-11-20', 'SELL', 'xx0000000017', '1', '120', 'RUB'];
    await openNewLedger();
    await submit(buy, 'accepted');
    await checkHolding(2);
    await submit(sell, 'accepted');
    await checkHolding(1);
    const buyWithChangedUnits = [...buy];
    buyWithChangedUnits[4] = '3';
    const excluded = [
        [['unknown', '2026-11-21', 'BUY', 'SYN-MISSING', '3', '90', 'RUB'], 'unknown'],
        [['ambiguous', '2026-11-21', 'BUY', 'DEMO', '3', '90', 'RUB'], 'ambiguous'],
        [['missing-units', '2026-11-21', 'BUY', 'XX0000000017', '', '90', 'RUB'], 'incomplete'],
        [['missing-price', '2026-11-21', 'BUY', 'XX0000000017', '3', '', 'RUB'], 'incomplete'],
        [buy, 'duplicate'],
        [buyWithChangedUnits, 'duplicate'],
    ];
    for (const [row, reason] of excluded) {
        await submit(row, reason);
        await checkHolding(1);
    }
    await page.reload();
    await checkHolding(1);
    assert.deepEqual(await section.locator('[data-import-status]').evaluateAll(
        rows => rows.map(row => row.dataset.importStatus)),
    ['duplicate', 'duplicate', 'incomplete', 'incomplete', 'ambiguous', 'unknown', 'accepted', 'accepted']);
    assert.equal(await section.locator('[data-import-status]').first().locator('pre').textContent(),
        buyWithChangedUnits.join('\t'));
    assert.equal(await page.locator('[data-entry-id]').count(), 2);
    const sellMonth = new URL(page.url()).pathname;
    assert.equal(await page.locator('[data-entry-id] [data-cash-change]').first().innerText(), '120 RUB');
    assert.equal(await page.locator('[data-movement-currency="RUB"] [data-net-cash]').innerText(), '120');
    await page.goto(sellMonth.replace('/2026-11/', '/2026-10/'));
    await checkHolding(2);
    await page.goto(sellMonth);
    await checkHolding(1);

    await submit(['buy-2', ...buy.slice(1)], 'accepted');
    await checkHolding(3);

    await openNewLedger();
    await submit(buy, 'accepted');
    await checkHolding(2);
    assert.equal(await section.locator('[data-import-status]').count(), 1);
});
