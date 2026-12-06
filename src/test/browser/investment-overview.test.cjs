const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

async function signInNewOwner(page) {
    const username = 'overview-' + randomUUID();
    const password = randomUUID();
    await page.goto('/register');
    const form = page.locator('form[action="/register"]');
    await form.locator('#username').fill(username);
    await form.locator('#password').fill(password);
    await form.locator('[name="privacyNotice"]').check();
    await form.locator('button[type="submit"]').click();
    await page.locator('#recovery-code').waitFor();
    await signIn(page, username, password);
}

async function switchLanguage(page, language) {
    const path = new URL(page.url()).pathname;
    const picker = page.locator('.language-picker');
    await picker.locator('select').selectOption(language);
    await Promise.all([page.waitForNavigation(), picker.locator('button').click()]);
    assert.equal(new URL(page.url()).pathname, path);
    assert.equal(await page.locator('html').getAttribute('lang'), language);
}

async function createAccount(page) {
    const accountName = 'Synthetic overview ' + randomUUID();
    const create = page.locator('#add-investment-account');
    await create.locator('[name="name"]').fill(accountName);
    await create.locator('button[type="submit"]').click();
    const account = page.locator('.investment-account').filter({ hasText: accountName });
    await account.locator('[data-investment-ledger]').click();
    return account;
}

async function addTransaction(page, type, fields) {
    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    await form.locator('[name="type"]').selectOption(type);
    for (const [name, value] of Object.entries(fields)) {
        await form.locator('[name="' + name + '"]').fill(value);
    }
    const saved = page.waitForResponse(response =>
        response.request().method() === 'POST' && response.url().endsWith('/ledger'));
    await form.locator('button[type="submit"]').click();
    assert.equal((await saved).status(), 302);
    await page.waitForLoadState('domcontentloaded');
}

test('ledger portfolio shows dated value, cash, flows, payouts and account drill-down', async t => {
    const page = await demoPage(t, true);
    await signInNewOwner(page);

    // November is the synthetic quote month.
    const overviewPath = '/investments/2026-11';
    await page.goto(overviewPath);
    const account = await createAccount(page);
    const ledgerUrl = page.url();
    await switchLanguage(page, 'en');
    const overview = page.locator('#ledger-overview');
    await overview.getByText('No transactions through the selected period.', { exact: true }).waitFor();
    await overview.getByText('No open positions.', { exact: true }).waitFor();
    await switchLanguage(page, 'ru');
    const add = (type, fields) => addTransaction(page, type, fields);

    await add('TRANSFER_IN', { date: '2026-11-25', amount: '10000' });
    await add('BUY', {
        date: '2026-11-26', instrument: 'XX0000000017', units: '50', unitPrice: '120', fee: '20',
    });
    await add('DIVIDEND', { date: '2026-11-27', instrument: 'XX0000000017', amount: '100' });
    await add('TRANSFER_IN', { date: '2026-12-01', amount: '500' });

    await page.goto(ledgerUrl);
    const rub = page.locator('#ledger-overview [data-currency="RUB"]');
    await rub.waitFor();
    for (const [metric, expected] of Object.entries({
        cash: '4080', inflows: '10000', outflows: '0', 'net-transfers': '10000', payouts: '100',
        value: '10080', change: '10080', profit: '80',
    })) {
        assert.equal(await rub.locator('[data-' + metric + ']').innerText(), expected, metric);
    }
    assert.equal(await rub.locator('[data-investment-result]').innerText(), '+80 RUB');
    assert.match(await page.locator('#portfolio-valuation-date').innerText(), /^2026-11-(2[7-9]|30)$/);
    await page.getByRole('link', { name: 'Позиции за выбранный месяц', exact: true }).tap();
    assert.equal(new URL(page.url()).hash, '#portfolio-holdings');
    const holding = page.locator('#ledger-overview li').filter({ hasText: 'XX0000000017' });
    assert.match(await holding.innerText(), /Количество: 50.*2026-11-27.*6000 RUB/s);

    async function assertFits() {
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
    }
    await assertFits();
    await page.goto(overviewPath);
    assert.equal(await rub.locator('[data-cash]').innerText(), '4080');
    assert.equal(await rub.locator('[data-value]').innerText(), '10080');
    assert.match(await holding.innerText(), /Количество: 50.*2026-11-27.*6000 RUB/s);
    await assertFits();
    await page.getByRole('link', { name: 'Операции по счетам', exact: true }).tap();
    await account.locator('[data-investment-ledger]').tap();
    await page.getByRole('link', { name: 'История операций', exact: true }).tap();
    // The editor contains all operation labels, so identify the dividend by its visible summary.
    const dividendSummary = page.locator('summary').filter({ hasText: 'Дивиденды' });
    await dividendSummary.tap();
    assert.match(await dividendSummary.innerText(), /100 RUB/);
    assert.equal(await page.locator('[data-entry-id]').filter({ has: dividendSummary }).locator('[name="amount"]').inputValue(), '100');
    await assertFits();

    await add('TRANSFER_IN', { date: '2026-11-27', amount: '250', currency: 'USD' });
    const usd = page.locator('#ledger-overview [data-currency="USD"]');
    await usd.waitFor();
    assert.equal(await usd.locator('[data-cash]').innerText(), '250');
    assert.equal(await rub.locator('[data-cash]').innerText(), '4080');

    await add('BUY', {
        date: '2026-11-27', instrument: 'UNQUOTED', units: '1', unitPrice: '25', currency: 'RUB',
    });
    for (const metric of ['value', 'change', 'profit']) {
        assert.equal(await rub.locator('[data-' + metric + ']').innerText(), 'Нет полной оценки', metric);
    }
    assert.equal(await rub.locator('[data-cash]').innerText(), '4055');
    assert.equal(await rub.locator('[data-inflows]').innerText(), '10000');
    for (const [metric, expected] of Object.entries({ value: '250', change: '250', profit: '0' })) {
        assert.equal(await usd.locator('[data-' + metric + ']').innerText(), expected, metric);
    }

    await switchLanguage(page, 'en');
    assert.equal(await page.locator('#account-overview-title').innerText(), 'Account overview · November 2026');
    assert.equal(await rub.locator('[data-value]').innerText(), 'Incomplete valuation');
    assert.equal(await rub.locator('[data-cash]').innerText(), '4055');
    assert.equal(await rub.locator('[data-net-transfers]').innerText(), '10000');
    assert.equal(await overview.locator('#portfolio-valuation-date').innerText(), 'November 30, 2026');
    assert.match(await holding.innerText(), /Quantity: 50.*November 27, 2026.*6000 RUB/s);
    assert.doesNotMatch(await overview.innerText(), /[А-Яа-яЁё]/u);

    await page.getByRole('link', { name: 'Back to accounts' }).click();
    await page.getByRole('heading', { name: 'Portfolio from the transaction ledger' }).waitFor();
    assert.equal(await usd.locator('[data-cash]').innerText(), '250');
    await page.route('**/investments/2026-11/overview', route => route.abort(), { times: 1 });
    await page.reload();
    await page.getByText('Could not load the valuation. Reload the page to try again.', { exact: true }).waitFor();
    await switchLanguage(page, 'ru');
    assert.equal(await rub.locator('[data-value]').innerText(), 'Нет полной оценки');
    assert.equal(await rub.locator('[data-cash]').innerText(), '4055');
});

test('portfolio combines two accounts and drill-down scopes totals and transactions', async t => {
    const page = await demoPage(t);
    await signInNewOwner(page);

    const overviewPath = '/investments/2026-10';
    await page.goto(overviewPath);
    const firstAccount = await createAccount(page);
    await addTransaction(page, 'TRANSFER_IN', { date: '2026-10-05', amount: '10000' });
    await addTransaction(page, 'INTEREST', { date: '2026-10-12', amount: '100' });
    const internalTransfer = { date: '2026-10-19', amount: '1000' };
    await addTransaction(page, 'TRANSFER_OUT', internalTransfer);

    await page.goto(overviewPath);
    await createAccount(page);
    await addTransaction(page, 'TRANSFER_IN', { date: '2026-10-06', amount: '3000' });
    await addTransaction(page, 'INTEREST', { date: '2026-10-13', amount: '40' });
    await addTransaction(page, 'TRANSFER_IN', internalTransfer);

    const overview = page.locator('#ledger-overview');
    const rub = overview.locator('[data-currency="RUB"]');
    async function assertTotals(expected) {
        assert.equal(await overview.locator('#portfolio-valuation-date').innerText(), '2026-10-31');
        for (const [metric, value] of Object.entries(expected)) {
            assert.equal(await rub.locator('[data-' + metric + ']').innerText(), value, metric);
        }
    }

    await page.goto(overviewPath);
    await assertTotals({
        value: '13140', cash: '13140', inflows: '14000', outflows: '1000',
        'net-transfers': '13000', payouts: '140', change: '13140', profit: '140',
    });

    await page.getByRole('link', { name: 'Операции по счетам', exact: true }).click();
    await firstAccount.locator('[data-investment-ledger]').click();
    await assertTotals({
        value: '9100', cash: '9100', inflows: '10000', outflows: '1000',
        'net-transfers': '9000', payouts: '100', change: '9100', profit: '100',
    });

    await page.getByRole('link', { name: 'История операций', exact: true }).click();
    const transactions = page.locator('[data-entry-id] summary');
    assert.deepEqual((await transactions.locator('[data-cash-change]').allTextContents()).sort(),
        ['-1000 RUB', '100 RUB', '10000 RUB']);
    const withdrawal = transactions.filter({ hasText: 'Вывод' });
    assert.equal(await withdrawal.locator('[data-cash-change]').innerText(), '-1000 RUB');
});

test('current drawdown and lifetime profit distinguish market loss from external flows', async t => {
    const page = await demoPage(t);
    await signInNewOwner(page);
    await page.goto('/investments/2026-11');
    await createAccount(page);
    const ledgerUrl = page.url();
    await switchLanguage(page, 'en');
    const rub = page.locator('#ledger-overview [data-currency="RUB"]');
    const add = (type, fields) => addTransaction(page, type, fields);

    async function assertPerformance(invested, profit, drawdown) {
        await page.goto(ledgerUrl);
        await rub.waitFor();
        assert.equal(await rub.locator('[data-net-invested]').innerText(), invested);
        assert.equal(await rub.locator('[data-investment-result]').innerText(), profit);
        assert.equal(await rub.locator('[data-drawdown]').innerText(), drawdown);
    }

    await add('TRANSFER_IN', { date: '2026-11-24', amount: '110000' });
    await add('TRANSFER_OUT', { date: '2026-11-25', amount: '10000' });
    await assertPerformance('100000', '0 RUB', '0%');

    await add('BUY', {
        date: '2026-11-26', instrument: 'DRAWDEMO', units: '1000', unitPrice: '100',
    });
    await assertPerformance('100000', '+8000 RUB', '−10%');
    assert.equal(await rub.locator('[data-first-observation]').getAttribute('datetime'), '2026-11-24');
    assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2026-11-26');
    assert.equal(await rub.locator('[data-performance-incomplete]').count(), 0);

    await add('TRANSFER_IN', { date: '2026-11-27', amount: '250', currency: 'USD' });
    await assertPerformance('100000', '+8000 RUB', '−10%');
    const usd = page.locator('#ledger-overview [data-currency="USD"]');
    assert.equal(await usd.locator('[data-investment-result]').innerText(), '0 USD');
    assert.equal(await usd.locator('[data-drawdown]').innerText(), '0%');
    assert.match(await page.locator('#ledger-overview').innerText(),
        /Results are separate by currency and exclude FX gains and losses from conversion/);

    await add('TRANSFER_IN', { date: '2026-11-27', amount: '4000', currency: 'RUB' });
    await assertPerformance('104000', '+8000 RUB', '−10%');
    assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2026-11-26');

    // Free up cash at the closing quote before withdrawing it.
    await add('SELL', { date: '2026-11-28', instrument: 'DRAWDEMO', units: '100', unitPrice: '108' });
    await add('TRANSFER_OUT', { date: '2026-11-28', amount: '8000' });
    await assertPerformance('96000', '+8000 RUB', '−10%');
    assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2026-11-26');

    await add('BUY', { date: '2026-11-29', instrument: 'UNQUOTED', units: '1', unitPrice: '25' });
    await assertPerformance('96000', 'Incomplete valuation', 'No reliable peak');
    await rub.locator('[data-performance-incomplete]').waitFor();
    assert.equal(await rub.locator('[data-peak-date]').count(), 0);

    await add('SELL', { date: '2026-11-30', instrument: 'UNQUOTED', units: '1', unitPrice: '25' });
    await assertPerformance('96000', '+8000 RUB', '0%');
    await rub.locator('[data-performance-incomplete]').waitFor();
    assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2026-11-30');

    await page.goto('/investments/2026-11');
    assert.equal(await rub.locator('[data-investment-result]').innerText(), '+8000 RUB');

    await page.goto(ledgerUrl);
    await add('BUY', { date: '2026-11-30', instrument: 'FXDEMO', units: '1', unitPrice: '5400', currency: 'RUB' });
    await page.goto(ledgerUrl);
    assert.equal(await usd.locator('[data-value]').innerText(), '310');
    for (const row of [rub, usd]) {
        assert.equal(await row.locator('[data-profit]').innerText(), 'Incomplete valuation');
        assert.equal(await row.locator('[data-investment-result]').innerText(), 'Incomplete valuation');
        assert.equal(await row.locator('[data-drawdown]').innerText(), 'No reliable peak');
        assert.match(await row.locator('[data-cross-currency-performance]').innerText(), /Trade and quote currencies differ/);
    }
});

test('external flows across zero preserve the original drawdown window', async t => {
    const page = await demoPage(t);
    await signInNewOwner(page);
    await page.goto('/investments/2026-11');
    await createAccount(page);
    const ledgerUrl = page.url();
    await switchLanguage(page, 'en');
    const rub = page.locator('#ledger-overview [data-currency="RUB"]');

    async function assertPerformance(netInvested) {
        await page.goto(ledgerUrl);
        assert.equal(await rub.locator('[data-net-invested]').innerText(), netInvested);
        assert.equal(await rub.locator('[data-investment-result]').innerText(), '0 RUB');
        assert.equal(await rub.locator('[data-drawdown]').innerText(), '0%');
        assert.equal(await rub.locator('[data-first-observation]').getAttribute('datetime'), '2026-11-24');
        assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2026-11-24');
        assert.equal(await rub.locator('[data-performance-incomplete]').count(), 0);
    }

    await addTransaction(page, 'TRANSFER_IN', { date: '2026-11-24', amount: '100' });
    await addTransaction(page, 'TRANSFER_OUT', { date: '2026-11-25', amount: '150' });
    await assertPerformance('-50');
    await addTransaction(page, 'TRANSFER_IN', { date: '2026-11-26', amount: '100' });
    await assertPerformance('50');
});

test('a market decline remains visible when a same-day withdrawal makes the balance negative', async t => {
    const page = await demoPage(t);
    await signInNewOwner(page);
    await page.goto('/investments/2026-11');
    await createAccount(page);
    const ledgerUrl = page.url();
    await switchLanguage(page, 'en');

    await addTransaction(page, 'TRANSFER_IN', { date: '2026-11-24', amount: '100000' });
    await addTransaction(page, 'BUY', {
        date: '2026-11-26', instrument: 'DRAWDEMO', units: '1000', unitPrice: '100',
    });
    await addTransaction(page, 'TRANSFER_OUT', { date: '2026-11-27', amount: '110000' });

    await page.goto(ledgerUrl);
    const rub = page.locator('#ledger-overview [data-currency="RUB"]');
    assert.equal(await rub.locator('[data-net-invested]').innerText(), '-10000');
    assert.equal(await rub.locator('[data-drawdown]').innerText(), '−10%');
    assert.equal(await rub.locator('[data-investment-result]').innerText(), '+8000 RUB');
    assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2026-11-26');
    assert.equal(await rub.locator('[data-first-observation]').getAttribute('datetime'), '2026-11-24');
    assert.equal(await rub.locator('[data-performance-incomplete]').count(), 0);
});

test('a stale quote breaks the overview drawdown window until a fresh quote arrives', async t => {
    const page = await demoPage(t);
    await signInNewOwner(page);
    await page.goto('/investments/2026-11');
    await createAccount(page);
    await switchLanguage(page, 'en');
    await addTransaction(page, 'TRANSFER_IN', { date: '2026-11-24', amount: '100' });
    await addTransaction(page, 'BUY', {
        date: '2026-11-26', instrument: 'DRAWDEMO', units: '1', unitPrice: '100',
    });
    const rub = page.locator('#ledger-overview [data-currency="RUB"]');

    await page.goto('/investments/2026-11');
    assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2026-11-26');
    assert.equal(await rub.locator('[data-performance-incomplete]').count(), 0);

    await page.goto('/investments/2026-12');
    assert.equal(await rub.locator('[data-drawdown]').innerText(), 'No reliable peak');
    assert.equal(await rub.locator('[data-peak-date]').count(), 0);
    await rub.locator('[data-performance-incomplete]').waitFor();

    await page.goto('/investments/2027-01');
    assert.equal(await rub.locator('[data-drawdown]').innerText(), '0%');
    assert.equal(await rub.locator('[data-first-observation]').getAttribute('datetime'), '2027-01-28');
    assert.equal(await rub.locator('[data-peak-date]').getAttribute('datetime'), '2027-01-28');
    await rub.locator('[data-performance-incomplete]').waitFor();
});

test('an unquoted position closed in another currency leaves both profits unavailable', async t => {
    const page = await demoPage(t);
    await signInNewOwner(page);
    await page.goto('/investments/2026-11');
    await createAccount(page);
    const ledgerUrl = page.url();
    await switchLanguage(page, 'en');
    await addTransaction(page, 'TRANSFER_IN', { date: '2026-11-24', amount: '100', currency: 'RUB' });
    await addTransaction(page, 'BUY', {
        date: '2026-11-25', instrument: 'UNQUOTED', units: '1', unitPrice: '25', currency: 'RUB',
    });
    await addTransaction(page, 'SELL', {
        date: '2026-11-26', instrument: 'UNQUOTED', units: '1', unitPrice: '30', currency: 'USD',
    });

    await page.goto(ledgerUrl);
    const overview = page.locator('#ledger-overview');
    await overview.getByText('No open positions.', { exact: true }).waitFor();
    for (const [currency, value] of Object.entries({ RUB: '75', USD: '30' })) {
        const row = overview.locator('[data-currency="' + currency + '"]');
        assert.equal(await row.locator('[data-value]').innerText(), value);
        for (const metric of ['profit', 'investment-result']) {
            assert.equal(await row.locator('[data-' + metric + ']').innerText(), 'Incomplete valuation');
        }
        assert.match(await row.locator('[data-cross-currency-performance]').innerText(), /offsetting trades use different currencies/);
    }
});

test('closing a position on its quote currency switch makes both currencies unavailable', async t => {
    const page = await demoPage(t);
    await signInNewOwner(page);
    await page.goto('/investments/2026-11');
    await createAccount(page);
    const ledgerUrl = page.url();
    await switchLanguage(page, 'en');
    await addTransaction(page, 'TRANSFER_IN', { date: '2026-11-25', amount: '100', currency: 'RUB' });
    await addTransaction(page, 'BUY', {
        date: '2026-11-26', instrument: 'FXSWITCH', units: '1', unitPrice: '100', currency: 'RUB',
    });
    await addTransaction(page, 'SELL', {
        date: '2026-11-27', instrument: 'FXSWITCH', units: '1', unitPrice: '1', currency: 'USD',
    });

    await page.goto(ledgerUrl);
    const overview = page.locator('#ledger-overview');
    await overview.getByText('No open positions.', { exact: true }).waitFor();
    for (const [currency, value] of Object.entries({ RUB: '0', USD: '1' })) {
        const row = overview.locator('[data-currency="' + currency + '"]');
        assert.equal(await row.locator('[data-value]').innerText(), value);
        assert.equal(await row.locator('[data-profit]').innerText(), 'Incomplete valuation');
        assert.equal(await row.locator('[data-investment-result]').innerText(), 'Incomplete valuation');
        assert.equal(await row.locator('[data-drawdown]').innerText(), 'No reliable peak');
    }
});

test('loading the portfolio overview keeps the monthly figures and accounts in place', async t => {
    for (const mobile of [true, false]) {
        const page = await demoPage(t, mobile);
        await signIn(page);
        let release;
        const held = new Promise(resolve => { release = resolve; });
        await page.route('**/investments/2027-03/overview', async route => {
            await held;
            const rows = Array.from({ length: 20 }, (_, i) => '<li>Holding ' + (i + 1) + '</li>').join('');
            await route.fulfill({ contentType: 'text/html', body: '<ul data-test-holdings>' + rows + '</ul>' });
        });
        const requested = page.waitForRequest(request => request.url().endsWith('/investments/2027-03/overview'));
        await page.goto('/investments/2027-03', { waitUntil: 'domcontentloaded' });
        await requested;
        const positions = () => page.locator('#investment-period, #investment-accounts')
            .evaluateAll(elements => elements.map(element => element.getBoundingClientRect().top + window.scrollY));
        try {
            const before = await positions();
            assert.equal(before.length, 2);
            await page.locator('a[href="#ledger-overview-title"]').waitFor();
            release();
            await page.locator('#ledger-overview [data-test-holdings]').waitFor();
            assert.deepEqual(await positions(), before);
        } finally {
            release();
        }
    }
});
