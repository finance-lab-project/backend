const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

async function addEntry(form, type, fields) {
    await form.locator('[name="type"]').selectOption(type);
    for (const [name, value] of Object.entries(fields)) {
        await form.locator('[name="' + name + '"]').fill(value);
    }
    await form.locator('button[type="submit"]').click();
}

test('dated manual entries can be reopened and edited from the investment account', async t => {
    const page = await demoPage(t);
    await signIn(page);

    const accountName = 'Synthetic ledger ' + randomUUID();
    await page.goto('/investments/2026-11');
    const createAccount = page.locator('#add-investment-account');
    await createAccount.locator('[name="name"]').fill(accountName);
    await createAccount.locator('button[type="submit"]').click();
    await page.locator('.investment-account').filter({ hasText: accountName })
        .locator('[data-investment-ledger]').click();
    const ledgerUrl = page.url();
    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    const entries = page.locator('[data-entry-id]');
    assert.equal(await entries.count(), 0);
    assert.equal(await page.locator('[data-snapshot-period]').count(), 0);

    await addEntry(form, 'TRANSFER_IN', { date: '2026-11-28', amount: '10000', currency: 'RUB' });
    const transfer = entries.filter({ has: page.locator('summary').filter({ hasText: 'Пополнение' }) });
    await transfer.waitFor();
    const transferId = await transfer.getAttribute('data-entry-id');

    await addEntry(form, 'BUY', {
        date: '2026-11-29', instrument: 'TEST-A', units: '2', unitPrice: '3000', currency: 'RUB', fee: '20',
    });
    await page.locator('summary').filter({ hasText: 'TEST-A' }).waitFor();
    await page.goto(ledgerUrl);
    const purchase = entries.filter({ hasText: 'TEST-A' });
    const purchaseId = await purchase.getAttribute('data-entry-id');
    assert.equal(await purchase.locator('[data-cash-change]').innerText(), '-6020 RUB');
    await purchase.locator('summary').click();
    for (const [name, value] of Object.entries({
        date: '2026-11-29', instrument: 'TEST-A', units: '2', unitPrice: '3000', currency: 'RUB', fee: '20',
    })) {
        assert.equal(await purchase.locator('[name="' + name + '"]').inputValue(), value);
    }
    await purchase.locator('[name="units"]').fill('1');
    await purchase.locator('button[type="submit"]').click();
    await purchase.locator('[data-cash-change]').filter({ hasText: /^-3020 RUB$/ }).waitFor();
    assert.deepEqual(await entries.evaluateAll(rows => rows.map(row => row.dataset.entryId)), [purchaseId, transferId]);
    assert.equal(await transfer.locator('[data-cash-change]').innerText(), '10000 RUB');

    const cashOperations = [
        { type: 'TRANSFER_OUT', date: '2026-11-23', amount: '500', currency: 'RUB', instrument: '', cashChange: '-500 RUB' },
        { type: 'DIVIDEND', date: '2026-11-24', amount: '12.5', currency: 'USD', instrument: 'TEST-A', cashChange: '12.5 USD' },
        { type: 'COUPON', date: '2026-11-25', amount: '75', currency: 'RUB', instrument: 'TEST-A', cashChange: '75 RUB' },
        { type: 'INTEREST', date: '2026-11-26', amount: '40', currency: 'RUB', instrument: '', cashChange: '40 RUB' },
        { type: 'TAX', date: '2026-11-27', amount: '15', currency: 'RUB', instrument: '', cashChange: '-15 RUB' },
        { type: 'COMMISSION', date: '2026-11-30', amount: '5', currency: 'RUB', instrument: '', cashChange: '-5 RUB' },
    ];
    for (const { type, cashChange, ...fields } of cashOperations) {
        await addEntry(form, type, fields);
        const entry = entries.filter({ has: page.locator('summary time[datetime="' + fields.date + '"]') });
        await entry.waitFor();
        const entryId = await entry.getAttribute('data-entry-id');
        await page.reload();
        assert.equal(await entry.getAttribute('data-entry-id'), entryId, type);
        assert.equal(await entry.locator('[data-cash-change]').innerText(), cashChange, type);
        await entry.locator('summary').click();
        for (const [name, value] of Object.entries({ type, ...fields })) {
            assert.equal(await entry.locator('[name="' + name + '"]').inputValue(), value, type + ' ' + name);
        }
    }

    await page.locator('nav.product-nav a').first().click();
    await page.locator('.actions a.primary').click();
    const contributions = page.locator('#month-form [name="contributions"]');
    assert.ok(await contributions.isEditable());
    await contributions.fill('1500');
    await page.locator('button[form="month-form"]').click();
    await page.locator('#save-success').waitFor();
    assert.equal((await page.locator('#actual-contributions').innerText()).replace(/\s/g, ''), '1500₽');
});

test('catalogue selection persists its ISIN and manual entry works when search fails', async t => {
    const page = await demoPage(t);
    await signIn(page);
    await page.goto('/investments/2026-11');

    const accountName = 'Synthetic catalogue ' + randomUUID();
    const createAccount = page.locator('#add-investment-account');
    await createAccount.locator('[name="name"]').fill(accountName);
    await createAccount.locator('button[type="submit"]').click();
    await page.locator('.investment-account').filter({ hasText: accountName })
        .locator('[data-investment-ledger]').click();

    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    const picker = form.locator('[data-instrument-search]');
    const results = picker.locator('li button');
    async function search(term, searchPicker = picker) {
        await searchPicker.getByRole('searchbox').fill(term);
        await searchPicker.getByRole('button', { name: 'Найти инструмент' }).click();
    }

    await search('demo');
    await results.filter({ hasText: 'XX0000000033' }).waitFor();
    assert.deepEqual(await results.allTextContents(), [
        'Синтетический Север · Акция · DEMO · XX0000000017',
        'Синтетический Север 01 · Облигация · DEMO · XX0000000025',
        'Синтетический Индекс · Фонд · DEMOF · XX0000000033',
    ]);

    await search('XX0000000033');
    await results.filter({ hasText: 'XX0000000033' }).waitFor();
    assert.equal(await results.count(), 1);

    await search('север');
    const isin = 'XX0000000025';
    const match = results.filter({ hasText: isin });
    await match.waitFor();
    assert.equal(await results.count(), 2);
    await match.click();
    assert.equal(await form.locator('[name="instrument"]').inputValue(), isin);
    await addEntry(form, 'BUY', { date: '2026-11-29', units: '2', unitPrice: '100', currency: 'RUB' });
    const purchase = page.locator('[data-entry-id]').filter({
        has: page.locator('summary').filter({ hasText: isin }),
    });
    const summary = purchase.locator('summary');
    await summary.waitFor();

    await page.reload();
    await summary.click();
    const editPicker = purchase.locator('[data-instrument-search]');
    await search(isin, editPicker);
    await editPicker.getByRole('button', {
        name: 'Синтетический Север 01 · Облигация · DEMO · XX0000000025', exact: true,
    }).waitFor();

    await page.route('**/ledger/instruments?*', route => route.fulfill({ status: 503 }));
    await page.reload();
    await summary.click();
    assert.equal(await purchase.locator('[name="instrument"]').inputValue(), isin);
    await search('север');
    await picker.getByRole('status').filter({ hasText: 'Каталог недоступен' }).waitFor();

    await addEntry(form, 'BUY', {
        date: '2026-11-30', instrument: 'MANUAL', units: '1', unitPrice: '100', currency: 'RUB',
    });
    await page.locator('[data-entry-id] summary').filter({ hasText: 'MANUAL' }).waitFor();
    await summary.waitFor();
});

test('monthly snapshots and dated payouts coexist without carrying account value into cash', async t => {
    const page = await demoPage(t);
    await signIn(page);
    const accountName = 'Synthetic transition ' + randomUUID();
    const account = page.locator('.investment-account').filter({ hasText: accountName });
    await page.goto('/investments/2026-10');
    const create = page.locator('#add-investment-account');
    await create.locator('[name="name"]').fill(accountName);
    await create.locator('button[type="submit"]').click();
    const accountId = await account.getAttribute('id');
    const saveSnapshot = async (targetAccount, value, income) => {
        await targetAccount.locator('[name="closingValue"]').fill(value);
        await targetAccount.locator('[name="creditedIncome"]').fill(income);
        await targetAccount.locator('button[type="submit"]').click();
        await targetAccount.getByRole('status').waitFor();
    };
    await saveSnapshot(account, '240000', '1000');
    await page.goto('/investments/2026-12');
    await saveSnapshot(account, '260000', '0');
    await page.goto('/investments/2026-11');
    const otherAccountName = 'Synthetic second account ' + randomUUID();
    const otherAccount = page.locator('.investment-account').filter({ hasText: otherAccountName });
    await create.locator('[name="name"]').fill(otherAccountName);
    await create.locator('button[type="submit"]').click();
    await saveSnapshot(otherAccount, '99000', '700');
    await otherAccount.locator('[data-investment-ledger]').click();

    const snapshot = page.locator('[data-snapshot-period]');
    const amount = async selector => (await page.locator(selector).innerText()).replace(/\s/g, '');
    const movements = page.locator('[data-movement-currency]');
    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    assert.equal(await snapshot.innerText(), '2026-11');
    assert.equal(await amount('[data-snapshot-value]'), '99000₽');
    await addEntry(form, 'INTEREST', { date: '2026-11-20', currency: 'RUB', amount: '700' });
    await page.locator('[data-entry-id] [data-cash-change]').filter({ hasText: /^700 RUB$/ }).waitFor();
    assert.deepEqual(await movements.locator('dd').allTextContents(), ['700', '700', '0']);

    await page.goto('/investments/2026-11');
    assert.equal(await account.locator('[name="closingValue"]').inputValue(), '');
    await account.locator('[data-investment-ledger]').click();

    assert.equal(await snapshot.innerText(), '2026-10');
    assert.equal(await amount('[data-snapshot-value]'), '240000₽');
    assert.equal(await amount('[data-snapshot-income]'), '1000₽');
    assert.equal(await movements.count(), 0);

    const operations = [
        ['INTEREST', { date: '2026-10-31', currency: 'RUB', amount: '1000' }],
        ['TRANSFER_IN', { date: '2026-11-01', currency: 'RUB', amount: '30' }],
        ['COUPON', { date: '2026-11-12', currency: 'RUB', amount: '6', instrument: 'XX0000000025' }],
        ['INTEREST', { date: '2026-11-13', currency: 'RUB', amount: '4' }],
        ['BUY', { date: '2026-11-14', currency: 'RUB', units: '2', unitPrice: '4', fee: '2', instrument: 'XX0000000033' }],
        ['TRANSFER_OUT', { date: '2026-11-15', currency: 'RUB', amount: '7', fee: '1' }],
        ['DIVIDEND', { date: '2026-11-30', currency: 'USD', amount: '12.5', fee: '0.5', instrument: 'XX0000000017' }],
        ['TAX', { date: '2026-11-30', currency: 'USD', amount: '2.5' }],
        ['INTEREST', { date: '2026-12-01', currency: 'RUB', amount: '500' }],
    ];
    for (const [type, fields] of operations) {
        const expectedCount = await page.locator('[data-entry-id]').count() + 1;
        await addEntry(form, type, fields);
        await page.waitForFunction(count => document.querySelectorAll('[data-entry-id]').length === count, expectedCount);
    }
    assert.deepEqual(await movements.filter({ has: page.locator('h3', { hasText: 'RUB' }) }).locator('dd').allTextContents(),
        ['22', '10', '23']);
    const usd = page.locator('[data-movement-currency="USD"]');
    assert.equal(await usd.locator('[data-payouts]').innerText(), '12.5');
    assert.equal(await usd.locator('[data-net-cash]').innerText(), '9.5');
    assert.equal(await usd.locator('[data-net-transfers]').innerText(), '0');
    assert.equal(await snapshot.innerText(), '2026-10');
    assert.equal(await amount('[data-snapshot-value]'), '240000₽');
    const monthlyMovements = page.locator('section[aria-labelledby="monthly-movements"]');
    assert.ok(await monthlyMovements.getByText('Для расчёта остатка денег нужен начальный остаток.', {
        exact: false,
    }).isVisible());
    assert.equal(await monthlyMovements.locator('dd').count(), 9);
    assert.equal(await amount('[data-booked-rub] [data-net-transfers]'), '23₽');
    assert.equal(await monthlyMovements.locator('dd:not([data-net-cash], [data-payouts], [data-net-transfers])').count(), 0);

    await page.goto('/investments/2026-10');
    await account.locator('[data-investment-ledger]').click();
    assert.equal(await snapshot.innerText(), '2026-10');
    assert.equal(await amount('[data-snapshot-income]'), '1000₽');
    assert.equal(await movements.count(), 1);
    assert.deepEqual(await movements.filter({ has: page.locator('h3', { hasText: 'RUB' }) }).locator('dd').allTextContents(),
        ['1000', '1000', '0']);

    await page.goto('/investments/2026-12');
    assert.equal(await account.getAttribute('id'), accountId);
    await account.locator('[data-investment-ledger]').click();
    assert.equal(await snapshot.innerText(), '2026-12');
    assert.equal(await amount('[data-snapshot-value]'), '260000₽');
    assert.equal(await amount('[data-snapshot-income]'), '0₽');
    assert.deepEqual(await movements.locator('dd').allTextContents(), ['500', '500', '0']);
});

test('ledger movements remain separate from a future-only month-end snapshot', async t => {
    const page = await demoPage(t);
    await signIn(page);
    const accountName = 'Future snapshot ' + randomUUID();
    await page.goto('/investments/2026-12');
    const create = page.locator('#add-investment-account');
    await create.locator('[name="name"]').fill(accountName);
    await create.locator('button[type="submit"]').click();
    const account = page.locator('.investment-account').filter({ hasText: accountName });
    await account.locator('[name="closingValue"]').fill('90000');
    await account.locator('[name="creditedIncome"]').fill('0');
    await account.locator('button[type="submit"]').click();
    await account.getByRole('status').waitFor();

    await page.goto('/investments/2026-11');
    await account.locator('[data-investment-ledger]').click();
    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    await addEntry(form, 'TRANSFER_IN', { date: '2026-11-10', amount: '30', currency: 'RUB' });
    await page.locator('[data-cash-change]').filter({ hasText: /^30 RUB$/ }).waitFor();
    await addEntry(form, 'INTEREST', { date: '2026-11-12', amount: '10', currency: 'RUB' });
    await page.locator('[data-cash-change]').filter({ hasText: /^10 RUB$/ }).waitFor();
    await page.reload();

    await page.getByText('К выбранному месяцу записей нет.', { exact: true }).waitFor();
    assert.equal(await page.locator('[data-snapshot-period], [data-snapshot-value]').count(), 0);
    const movements = page.locator('section[aria-labelledby="monthly-movements"]');
    const rub = movements.locator('[data-movement-currency="RUB"]');
    assert.equal(await rub.locator('[data-net-cash]').innerText(), '40');
    assert.equal(await rub.locator('[data-payouts]').innerText(), '10');
    assert.equal(await rub.locator('[data-net-transfers]').innerText(), '30');
    const booked = movements.locator('[data-booked-rub]');
    const totals = await booked.locator('dd').allTextContents();
    assert.deepEqual(totals.map(value => value.replace(/\s/g, '')), ['40₽', '10₽', '30₽']);
    const overview = page.locator('#ledger-overview [data-currency="RUB"]');
    assert.equal(await overview.locator('[data-cash]').innerText(), 'Нет полной оценки');
    assert.equal(await overview.locator('[data-value]').innerText(), 'Нет полной оценки');
    assert.equal(await overview.locator('[data-payouts]').innerText(), '10');
    assert.equal(await overview.locator('[data-net-transfers]').innerText(), '30');
    await movements.getByText('Для расчёта остатка денег нужен начальный остаток.', { exact: false }).waitFor();
    const picker = page.locator('.language-picker');
    await picker.locator('select').selectOption('en');
    await Promise.all([page.waitForNavigation(), picker.locator('button').click()]);
    try {
        await page.getByText('No balance has been recorded by the selected month.', { exact: true }).waitFor();
        assert.equal(await rub.getByText('Net cash movement', { exact: true }).count(), 1);
        assert.equal(await overview.locator('[data-cash]').innerText(), 'Incomplete valuation');
        assert.equal(await rub.locator('[data-net-cash]').innerText(), '40');
    } finally {
        await picker.locator('select').selectOption('ru');
        await Promise.all([page.waitForNavigation(), picker.locator('button').click()]);
    }
});

const missingRate = 'Неполный итог в ₽ · нет сохранённого курса';

for (const [scenario, exchangeRate, netCash, payouts] of [
    ['booked USD rate', '90', '930 ₽', '900 ₽'],
    ['missing USD rate', '', missingRate, missingRate],
]) {
    test('monthly ledger renders RUB totals with a ' + scenario, async t => {
        const page = await demoPage(t);
        await signIn(page);
        await page.goto('/investments/2026-11');

        const accountName = 'Synthetic monthly FX ' + randomUUID();
        const create = page.locator('#add-investment-account');
        await create.locator('[name="name"]').fill(accountName);
        await create.locator('button[type="submit"]').click();
        await page.locator('.investment-account').filter({ hasText: accountName })
            .locator('[data-investment-ledger]').click();

        const form = page.locator('section[aria-labelledby="add-transaction"] form');
        await addEntry(form, 'TRANSFER_IN', { date: '2026-11-10', amount: '30', currency: 'RUB' });
        await page.locator('[data-cash-change]').filter({ hasText: /^30 RUB$/ }).waitFor();
        // This date precedes the first synthetic FX publication.
        await addEntry(form, 'INTEREST', { date: '2026-11-12', amount: '10', currency: 'USD', exchangeRate });
        await page.locator('[data-cash-change]').filter({ hasText: /^10 USD$/ }).waitFor();

        const usd = page.locator('[data-movement-currency="USD"]');
        assert.equal(await usd.locator('[data-net-cash]').innerText(), '10');
        assert.equal(await usd.locator('[data-payouts]').innerText(), '10');

        const booked = page.locator('[data-booked-rub]');
        for (const [selector, expected] of [
            ['[data-net-cash]', netCash],
            ['[data-payouts]', payouts],
            ['[data-net-transfers]', '30 ₽'],
        ]) {
            assert.equal((await booked.locator(selector).innerText()).replace(/\s+/g, ' '), expected, selector);
        }
    });
}
