const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { setTimeout: delay } = require('node:timers/promises');
const { demoPage, signIn } = require('./fixture.cjs');

test('synthetic valuation refresh retains the last dated quote on failure and retries on the selected interval', async t => {
    const page = await demoPage(t);
    await signIn(page);
    await page.goto('/investments/2026-11');

    const accountName = 'Synthetic valuation ' + randomUUID();
    const accountForm = page.locator('#add-investment-account');
    await accountForm.locator('[name="name"]').fill(accountName);
    await accountForm.locator('button[type="submit"]').click();
    await page.locator('.investment-account').filter({ hasText: accountName })
        .locator('[data-investment-ledger]').click();

    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    for (const instrument of ['XX0000000017', 'XX0000000025']) {
        await form.locator('[name="type"]').selectOption('BUY');
        for (const [name, value] of Object.entries({
            date: '2026-11-26', instrument, units: '2', unitPrice: '100', currency: 'RUB',
        })) {
            await form.locator('[name="' + name + '"]').fill(value);
        }
        await Promise.all([
            page.waitForResponse(response => response.url().endsWith('/ledger/valuations')),
            form.locator('button[type="submit"]').click(),
        ]);
    }

    const panel = page.locator('#market-valuations');
    const rows = panel.locator('[data-positions] li');
    const row = rows.filter({ hasText: 'XX0000000025' });
    const status = panel.getByRole('status');
    const refresh = panel.getByRole('button', { name: 'Обновить котировки' });
    const interval = panel.locator('[data-interval]');
    await row.waitFor();
    const lastQuote = await row.innerText();
    const lastPortfolio = await rows.allTextContents();
    assert.equal(lastPortfolio.length, 2);
    assert.match(lastPortfolio.join('\n'), /XX0000000017.*Оценка: 240 RUB/);
    for (const detail of [
        'XX0000000025', 'Синтетические данные (формат MOEX)', 'DEMO-B', '95 % от номинала',
        'Дата торгов: 2026-11-27', 'Номинал: 1000 RUB', 'НКД за единицу: 10 RUB',
        'Оценка без НКД: 1900 RUB', 'Оценка: 1920 RUB',
    ]) {
        assert.ok(lastQuote.includes(detail), detail);
    }
    assert.doesNotMatch(lastQuote, /Котировка устарела/);

    const endpoint = '**/ledger/valuations';
    let attempts = 0;
    let holdRequest;
    const pending = new Promise(resolve => { holdRequest = resolve; });
    await page.route(endpoint, async route => {
        attempts++;
        if (attempts === 1) {
            holdRequest(route);
            return;
        }
        const response = await route.fetch();
        // Simulate a serial portfolio lookup whose successful response exceeds ten seconds.
        await delay(11_000);
        await route.fulfill({ response });
    });

    await page.clock.install({ time: new Date('2026-11-28T09:00:00Z') });
    await interval.selectOption('1');
    const periodicPortfolio = await rows.allTextContents();
    await page.clock.fastForward(60_000);
    const request = await pending;
    await status.filter({ hasText: 'Обновление котировок' }).waitFor();
    await page.clock.fastForward(120_000);
    assert.equal(attempts, 1);
    assert.equal(await refresh.isDisabled(), true);
    assert.deepEqual(await rows.allTextContents(), periodicPortfolio);

    await request.fulfill({ status: 503 });
    await status.filter({ hasText: 'Показаны последние полученные данные' }).waitFor();
    assert.deepEqual(await rows.allTextContents(), periodicPortfolio);

    const updated = page.waitForResponse(response => response.url().endsWith('/ledger/valuations'));
    await page.clock.fastForward(60_000);
    assert.equal((await updated).status(), 200);
    await status.filter({ hasText: 'Котировки проверены' }).waitFor();
    assert.deepEqual(await rows.allTextContents(), periodicPortfolio);
    assert.equal(attempts, 2);
    await interval.selectOption('0');
    await page.clock.fastForward(120_000);
    assert.equal(attempts, 2);
});

const quoteFixture = {
    instrument: 'TEST', units: '2', source: 'MOEX ISS', board: 'TQBR',
    currency: 'RUB', quoteUnit: 'за единицу', stale: false, nominal: null,
};

async function openValuationPanel(t, time, handler) {
    const page = await demoPage(t);
    await signIn(page);
    await page.goto('/investments/2026-11');
    const accountName = 'Mocked valuation ' + randomUUID();
    const accountForm = page.locator('#add-investment-account');
    await accountForm.locator('[name="name"]').fill(accountName);
    await accountForm.locator('button[type="submit"]').click();
    await page.clock.install({ time: new Date(time) });
    if (handler) await page.route('**/ledger/valuations', handler);
    await page.locator('.investment-account').filter({ hasText: accountName })
        .locator('[data-investment-ledger]').click();
    return { page, panel: page.locator('#market-valuations') };
}

test('manual and scheduled refresh render advancing dated quotes from the valuation endpoint', async t => {
    const quotes = [
        { price: '120', tradeDate: '2026-11-03', ageDays: 3, value: '240' },
        { price: '125', tradeDate: '2026-11-05', ageDays: 1, value: '250' },
        { price: '130', tradeDate: '2026-11-06', ageDays: 0, value: '260' },
        { price: '130', tradeDate: '2026-11-06', ageDays: 22, value: '260', stale: true },
    ];
    let revision = 0;
    let requests = 0;
    const { page, panel } = await openValuationPanel(t, '2026-11-06T09:00:00Z', route => {
        requests++;
        return route.fulfill({ headers: { 'X-Quote-Refreshed-At': '2026-11-06T09:00:00Z' }, json: [{
            ...quoteFixture,
            ...quotes[revision],
        }] });
    });
    const row = panel.locator('[data-positions] li');
    async function assertQuote(quote) {
        await row.filter({ hasText: 'Дата торгов: ' + quote.tradeDate }).waitFor();
        const details = await row.innerText();
        for (const expected of [
            'MOEX ISS', 'Режим торгов: TQBR', 'Валюта: RUB',
            'Котировка: ' + quote.price + ' за единицу',
            'Возраст (дней): ' + quote.ageDays, 'Оценка: ' + quote.value + ' RUB',
        ]) {
            assert.ok(details.includes(expected), expected);
        }
    }

    await assertQuote(quotes[0]);
    revision = 1;
    await panel.getByRole('button', { name: 'Обновить котировки' }).click();
    await assertQuote(quotes[1]);
    await panel.locator('[data-interval]').selectOption('1');
    revision = 2;
    await page.clock.fastForward(60_000);
    await assertQuote(quotes[2]);
    assert.equal(requests, 3);

    await panel.locator('[data-interval]').selectOption('0');
    await page.clock.setSystemTime(new Date('2026-11-28T09:00:00Z'));
    revision = 3;
    await panel.getByRole('button', { name: 'Обновить котировки' }).click();
    await row.filter({ hasText: 'Возраст (дней): 22' }).waitFor();
    await assertQuote(quotes[3]);
    assert.doesNotMatch(await row.innerText(), /Котировка устарела/);
});

const beforeMoscowMidnight = '2026-12-04T20:59:30Z';
const retainedQuote = {
    ...quoteFixture, tradeDate: '2026-11-27', ageDays: 7, price: '130', value: '260',
};

test('periodic mode ages the retained quote at Moscow midnight and warns after a failed refresh', async t => {
    let requests = 0;
    const { page, panel } = await openValuationPanel(t, beforeMoscowMidnight, route =>
        ++requests === 1 ? route.fulfill({ json: [retainedQuote] }) : route.fulfill({ status: 503 }));
    const row = panel.locator('[data-positions] li');
    await row.waitFor();
    await panel.locator('[data-interval]').selectOption('1');
    const before = await row.innerText();
    assert.match(before, /Возраст \(дней\): 7/);
    assert.doesNotMatch(before, /Котировка устарела/);

    await page.clock.fastForward(31_000);
    await row.filter({ hasText: 'Котировка устарела' }).waitFor();
    assert.equal(requests, 1);
    await page.clock.fastForward(60_000);
    await panel.getByRole('status').filter({ hasText: 'Не удалось обновить котировки' }).waitFor();
    assert.equal(requests, 2);
    const after = await row.innerText();
    assert.match(after, /Возраст \(дней\): 8 · Котировка устарела/);
    assert.equal(after.replace('8 · Котировка устарела', '7'), before);
});

test('a periodic refresh failure before Moscow midnight keeps its status while the cached quote ages', async t => {
    let requests = 0;
    const { page, panel } = await openValuationPanel(t, '2026-12-04T20:58:30Z', route =>
        ++requests === 1 ? route.fulfill({ json: [retainedQuote] }) : route.fulfill({ status: 503 }));
    const row = panel.locator('[data-positions] li');
    const status = panel.getByRole('status');
    await row.waitFor();
    await panel.locator('[data-interval]').selectOption('1');

    await page.clock.fastForward(60_000);
    await status.filter({ hasText: 'Не удалось обновить котировки' }).waitFor();
    const failure = await status.innerText();
    const before = await row.innerText();
    assert.match(before, /Возраст \(дней\): 7/);
    assert.doesNotMatch(before, /Котировка устарела/);
    assert.equal(requests, 2);

    await page.clock.fastForward(31_000);
    await row.filter({ hasText: 'Котировка устарела' }).waitFor();
    assert.equal(await row.innerText(), before.replace('Возраст (дней): 7',
        'Возраст (дней): 8 · Котировка устарела'));
    assert.equal(await status.innerText(), failure);
    assert.equal(requests, 2);
});

test('manual mode preserves the dated quote and last successful button refresh across Moscow midnight', async t => {
    let requests = 0;
    const { page, panel } = await openValuationPanel(t, beforeMoscowMidnight, route =>
        ++requests <= 2 ? route.fulfill({ headers: { 'X-Quote-Refreshed-At': beforeMoscowMidnight },
            json: [retainedQuote] }) : route.fulfill({ status: 503 }));
    const row = panel.locator('[data-positions] li');
    const lastRefresh = panel.locator('[data-manual-refresh] time');
    const refresh = panel.getByRole('button', { name: 'Обновить котировки' });
    await row.waitFor();
    assert.equal(await lastRefresh.innerText(), '—');
    assert.equal(await lastRefresh.getAttribute('datetime'), null);
    assert.equal(await panel.locator('[data-no-success]').isVisible(), true);
    await refresh.click();
    await lastRefresh.filter({ hasText: '(МСК)' }).waitFor();
    const successfulTime = await lastRefresh.getAttribute('datetime');
    const displayedTime = await lastRefresh.innerText();
    const successfulSource = panel.locator('[data-successful-source]');
    assert.equal(await successfulSource.innerText(), 'MOEX ISS · Дата торгов: 2026-11-27');
    assert.match(successfulTime, /^2026-12-04T20:59:/);
    const before = await row.innerText();
    assert.match(before, /Дата торгов: 2026-11-27 · Возраст \(дней\): 7/);

    await page.clock.fastForward(31_000);
    await refresh.click();
    await panel.getByRole('status').filter({ hasText: 'Не удалось обновить котировки' }).waitFor();
    assert.equal(requests, 3);
    assert.equal(await row.innerText(), before);
    assert.equal(await lastRefresh.getAttribute('datetime'), successfulTime);
    assert.equal(await lastRefresh.innerText(), displayedTime);
    assert.equal(await successfulSource.innerText(), 'MOEX ISS · Дата торгов: 2026-11-27');
    assert.doesNotMatch(await row.innerText(), /Котировка устарела/);
});

test('a real manual refresh saves a partial portfolio and retains it after an all-missing refresh', async t => {
    const { page, panel } = await openValuationPanel(t, beforeMoscowMidnight);
    const refresh = panel.locator('[data-refresh]');
    const lastRefresh = panel.locator('[data-manual-refresh] time');
    const source = panel.locator('[data-successful-source]');
    const rows = panel.locator('[data-positions] li');
    async function trade(type, instrument) {
        const form = page.locator('section[aria-labelledby="add-transaction"] form');
        await form.locator('[name="type"]').selectOption(type);
        for (const [key, value] of Object.entries({
            date: '2026-11-26', instrument, units: '2', unitPrice: '100', currency: 'RUB',
        })) await form.locator('[name="' + key + '"]').fill(value);
        await Promise.all([page.waitForNavigation(), form.locator('button[type="submit"]').click()]);
    }

    async function manualPost(expectedStatus) {
        const [response] = await Promise.all([
            page.waitForResponse(response => response.url().endsWith('/ledger/valuations')
                && response.request().method() === 'POST'),
            refresh.click(),
        ]);
        const request = response.request();
        assert.match(request.headers()['content-type'], /^application\/x-www-form-urlencoded/);
        assert.ok(new URLSearchParams(request.postData()).get('_csrf'));
        assert.equal(response.status(), expectedStatus);
        return response;
    }

    await trade('BUY', 'XX0000000017');
    await trade('BUY', 'NOQUOTE');
    await rows.filter({ hasText: 'NOQUOTE · Количество: 2 · Нет котировки' }).waitFor();
    const response = await manualPost(200);
    await lastRefresh.filter({ hasText: '(МСК)' }).waitFor();
    const succeededAt = await lastRefresh.getAttribute('datetime');
    assert.equal(succeededAt, response.headers()['x-quote-refreshed-at']);
    const successfulSource = await source.innerText();
    const quotes = await rows.allTextContents();
    assert.match(successfulSource, /Синтетические данные.*2026-11-27/);
    assert.equal(quotes.length, 2);
    assert.match(quotes.join(' '), /Оценка: 240 RUB/);
    assert.match(quotes.join(' '), /NOQUOTE · Количество: 2 · Нет котировки/);

    await page.reload();
    await lastRefresh.filter({ hasText: '(МСК)' }).waitFor();
    assert.equal(await lastRefresh.getAttribute('datetime'), succeededAt);
    await page.clock.fastForward(31_000);
    await trade('SELL', 'XX0000000017');
    await panel.getByRole('status').filter({ hasText: 'Котировки проверены' }).waitFor();
    assert.equal(await rows.count(), 1);
    await manualPost(503);
    const failure = panel.getByRole('status').filter({ hasText: 'Не удалось обновить котировки' });
    await failure.waitFor();
    assert.deepEqual(await rows.allTextContents(), quotes);
    await page.reload();
    await failure.waitFor();
    assert.equal(await lastRefresh.getAttribute('datetime'), succeededAt);
    assert.equal(await source.innerText(), successfulSource);
    assert.deepEqual(await rows.allTextContents(), quotes);
    assert.doesNotMatch(quotes.join(' '), /Котировка устарела/);
});

test('verified ticker and ISIN executions share one live and saved ledger position', async t => {
    const page = await demoPage(t);
    await signIn(page);
    await page.goto('/investments/2026-11');
    const name = 'Dated identity ' + randomUUID();
    const create = page.locator('#add-investment-account');
    await create.locator('[name=name]').fill(name);
    await create.locator('button[type=submit]').click();
    await page.locator('.investment-account').filter({ hasText: name }).locator('[data-investment-ledger]').click();
    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    const isin = 'XX0000000033';
    for (const [date, type, instrument, units] of [
        ['2026-11-23', 'BUY', 'DEMOF', '1'], ['2026-11-24', 'SELL', isin, '1'],
        ['2026-11-25', 'BUY', isin, '0.5'], ['2026-11-26', 'BUY', 'DEMOF', '0.5'],
        ['2026-11-26', 'BUY', 'DEMO', '1'],
    ]) {
        await form.locator('[name=type]').selectOption(type);
        for (const [key, value] of Object.entries({ date, instrument, units, unitPrice: '40', currency: 'RUB' })) {
            await form.locator('[name="' + key + '"]').fill(value);
        }
        await Promise.all([page.waitForNavigation(), form.locator('button[type=submit]').click()]);
    }
    const panel = page.locator('#market-valuations');
    const rows = panel.locator('[data-positions] li');
    const verified = rows.filter({ hasText: /XX0000000033 · Количество: 1 ·.*Оценка: 40 RUB/ });
    const unpriced = rows.filter({ hasText: /^DEMO · Количество: 1 · Нет котировки$/ });
    await verified.waitFor();
    await unpriced.waitFor();
    assert.equal(await rows.count(), 2);
    const entries = page.locator('[data-entry-id]');
    assert.equal(await entries.getByText('DEMOF', { exact: true }).count(), 2);
    assert.equal(await entries.getByText(isin, { exact: true }).count(), 2);
    assert.equal(await entries.getByText('DEMO', { exact: true }).count(), 1);
    const [response] = await Promise.all([
        page.waitForResponse(r => r.url().endsWith('/ledger/valuations') && r.request().method() === 'POST'),
        panel.locator('[data-refresh]').click(),
    ]);
    assert.equal(response.status(), 200);
    const holdings = positions => positions.map(p => [p.instrument, p.units, p.price, p.value]);
    const expected = [[isin, '1', '40', '40'], ['DEMO', '1', null, null]];
    assert.deepEqual(holdings(await response.json()), expected);
    const stamp = response.headers()['x-quote-refreshed-at'];
    assert.ok(stamp);

    // Exercise the retained panel when the live quote request is unavailable.
    await page.route('**/ledger/valuations', route => route.fulfill({ status: 503 }));
    await page.reload();
    const saved = JSON.parse(await panel.getAttribute('data-quotes'));
    assert.deepEqual(holdings(saved), expected);
    assert.equal(await panel.getAttribute('data-succeeded-at'), stamp);
    await verified.waitFor();
    await unpriced.waitFor();
    assert.equal(await rows.count(), 2);
    assert.equal(await panel.locator('[data-manual-refresh] time').getAttribute('datetime'), stamp);
});
