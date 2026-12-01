const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

const compact = text => text.replace(/\s/g, '');

async function addAccount(page, name, month) {
    await page.goto('/investments/' + month);
    const form = page.locator('#add-investment-account');
    await form.locator('[name="name"]').fill(name);
    await form.getByRole('button', { name: 'Добавить счёт' }).click();
    const account = page.locator('.investment-account').filter({ has: page.getByText(name, { exact: true }) });
    await account.waitFor();
    return account;
}

async function addEntry(page, fields) {
    const form = page.locator('section[aria-labelledby="add-transaction"] form');
    await form.locator('[name="type"]').selectOption(fields.type);
    for (const [key, value] of Object.entries(fields)) {
        if (key !== 'type') await form.locator('[name="' + key + '"]').fill(value);
    }
    await Promise.all([
        page.waitForNavigation(),
        form.getByRole('button', { name: 'Добавить', exact: true }).click(),
    ]);
}

async function saveCouponSchedule(page, instrument) {
    await page.getByRole('link', { name: 'Календарь купонов' }).click();
    const schedule = page.locator('main form');
    // Fixture trades settle on their recorded dates. Entitlement uses the November 30 close.
    // Accrual uses Actual/365 Fixed. The published 30 RUB per bond is payable on December 3.
    for (const [name, value] of Object.entries({
        instrument, paymentDate: '2026-12-03', recordDate: '2026-11-30',
        perUnit: '30', currency: 'RUB', dayCount: 'Actual/365 Fixed',
    })) {
        await schedule.locator('[name="' + name + '"]').fill(value);
    }
    await schedule.locator('[name="confirmEntitlement"]').check();
    await Promise.all([
        page.waitForNavigation(),
        schedule.getByRole('button', { name: 'Сохранить график' }).click(),
    ]);
}

async function assertThreeUnits(page, ledgerUrl, instrument) {
    const valuations = await page.request.get(ledgerUrl + '/valuations');
    assert.ok(valuations.ok());
    assert.deepEqual((await valuations.json()).filter(position => position.instrument === instrument)
        .map(position => position.units), ['3']);
}

test('scheduled coupon survives a late purchase and stays separate from credited income', async t => {
    const page = await demoPage(t);
    await signIn(page);

    const account = await addAccount(page, 'Scheduled coupon ' + randomUUID(), '2026-12');
    await account.locator('[data-investment-ledger]').click();
    const ledgerUrl = page.url();
    const instrument = 'XX0000000025';
    const buy = { type: 'BUY', currency: 'RUB', instrument, unitPrice: '1000' };
    await addEntry(page, { ...buy, date: '2026-11-27', units: '2' });

    await saveCouponSchedule(page, instrument);
    const scheduleUrl = page.url();
    const expected = page.locator('[data-expected]');
    assert.deepEqual(await expected.allTextContents(), ['Ожидаемая выплата: 60 RUB']);

    await page.goto(ledgerUrl);
    await addEntry(page, { ...buy, date: '2026-12-01', units: '1' });
    await assertThreeUnits(page, ledgerUrl, instrument);
    const payouts = page.locator('[data-movement-currency="RUB"] [data-payouts]');
    assert.equal(await payouts.innerText(), '0');
    await page.goto(scheduleUrl);
    assert.deepEqual(await expected.allTextContents(), ['Ожидаемая выплата: 60 RUB']);

    await page.goto(ledgerUrl);
    await addEntry(page, { type: 'COUPON', currency: 'RUB', instrument, date: '2026-12-03', amount: '57' });
    assert.equal(await payouts.innerText(), '57');
    await page.goto(scheduleUrl);
    assert.deepEqual(await expected.allTextContents(), ['Ожидаемая выплата: 60 RUB']);
});

test('first coupon forecast uses entitlement when both purchases are already recorded', async t => {
    const page = await demoPage(t);
    await signIn(page);

    const account = await addAccount(page, 'Coupon entitlement ' + randomUUID(), '2026-12');
    await account.locator('[data-investment-ledger]').click();
    const ledgerUrl = page.url();
    const instrument = 'XX0000000025';
    const buy = { type: 'BUY', currency: 'RUB', instrument, unitPrice: '1000' };
    await addEntry(page, { ...buy, date: '2026-11-27', units: '2' });
    await addEntry(page, { ...buy, date: '2026-12-01', units: '1' });
    await assertThreeUnits(page, ledgerUrl, instrument);

    await saveCouponSchedule(page, instrument);
    assert.deepEqual(await page.locator('[data-eligible-units]').allTextContents(),
        ['Подтверждённое количество облигаций на конец даты фиксации: 2']);
    assert.deepEqual(await page.locator('[data-expected]').allTextContents(), ['Ожидаемая выплата: 60 RUB']);
});

test('historical ledger conversion stays fixed and the two account valuations stay separate', async t => {
    const page = await demoPage(t);
    await signIn(page, 'owner-b');

    const historyName = 'FX history ' + randomUUID();
    const history = await addAccount(page, historyName, '2026-11');
    await history.locator('[data-investment-ledger]').click();
    for (const [currency, unitPrice, exchangeRate] of [['USD', '100', '90'], ['EUR', '50', '100']]) {
        await addEntry(page, { date: '2026-11-29', type: 'BUY', currency, instrument: 'MANUAL',
            units: '1', unitPrice, exchangeRate });
    }
    const historyUrl = page.url();
    assert.match(compact(await page.locator('#historical-total').innerText()), /14000₽/);
    assert.match(await page.locator('[data-historical-rub]').first().innerText(), /Ручной курс · 2026-11-29/);

    await page.goto('/exchange-rates?date=2026-11-29');
    const refresh = page.getByRole('button', { name: 'Обновить курсы валют' });
    await page.locator('#fx-no-success').waitFor();
    await refresh.click();
    await page.getByRole('status').filter({ hasText: 'Курсы обновлены' }).waitFor();
    assert.match(await page.locator('#fx-usd').innerText(), /^90 ₽.*2026-11-27/);

    await page.locator('[name="date"]').fill('2026-12-01');
    await refresh.click();
    await page.getByRole('status').filter({ hasText: 'Курсы обновлены' }).waitFor();
    const success = await page.locator('#fx-success').getAttribute('datetime');
    const rate = await page.locator('#fx-usd').innerText();
    assert.match(rate, /^95 ₽/);
    await page.locator('[name="date"]').fill('2026-11-26');
    await refresh.click();
    await page.getByRole('status').filter({ hasText: 'Не удалось обновить курсы' }).waitFor();
    assert.equal(await page.locator('#fx-success').getAttribute('datetime'), success);
    assert.equal(await page.locator('#fx-usd').innerText(), rate);
    await page.goto(historyUrl);
    assert.match(compact(await page.locator('#historical-total').innerText()), /14000₽/);

    const accountName = 'FX valuations ' + randomUUID();
    const account = await addAccount(page, accountName, '2026-11');
    await account.getByText('Дополнительный остаток в RUB, USD и EUR').click();
    await account.locator('[name="closingValue-USD"]').fill('100.00');
    await account.locator('[name="creditedIncome"]').fill('0');
    await account.getByRole('button', { name: 'Сохранить' }).click();
    await account.getByText('Данные сохранены.').waitFor();
    await account.locator('[data-investment-ledger]').click();
    await addEntry(page, { date: '2026-11-27', type: 'TRANSFER_IN', currency: 'USD', amount: '100' });
    await addEntry(page, { date: '2026-11-27', type: 'BUY', currency: 'USD', instrument: 'FXDEMO',
        units: '2', unitPrice: '50' });
    await page.getByRole('link', { name: 'К счетам' }).click();
    assert.equal(compact(await account.locator('[data-closing-rub]').innerText()), '9000₽');
    assert.equal(compact(await account.locator('[data-market-rub]').innerText()), '10800₽');
    assert.match(await account.locator('.account-valuations').innerText(), /Рыночная стоимость по операциям · 2026-11-30/);

    await page.goto('/fire');
    const selection = page.locator('#fire-accounts-form');
    const checkbox = selection.getByLabel(accountName, { exact: true });
    await checkbox.check();
    await selection.getByRole('button', { name: 'Сохранить выбор счетов' }).click();
    const values = selection.locator(':scope > div').filter({
        has: page.getByRole('checkbox', { name: accountName, exact: true }),
    });
    assert.equal(compact(await values.locator('[data-closing-rub]').innerText()), '9000₽');
    assert.equal(compact(await values.locator('[data-market-rub]').innerText()), '10800₽');
    assert.deepEqual(await values.locator('.account-valuations dt').allTextContents(), [
        'Остаток на конец месяца · 2026-11-30',
        'Рыночная стоимость по операциям · 2026-11-30',
    ]);

    await page.goto('/investments/2026-11');
    await account.locator('[data-investment-ledger]').click();
    await addEntry(page, { date: '2026-11-27', type: 'BUY', currency: 'USD', instrument: 'NOQUOTE',
        units: '1', unitPrice: '1' });
    for (const [path, row] of [['/investments/2026-11', account], ['/fire', values]]) {
        await page.goto(path);
        assert.equal(compact(await row.locator('[data-closing-rub]').innerText()), '9000₽');
        assert.match(await row.locator('[data-market-rub]').innerText(), /Нет полной оценки.*NOQUOTE/);
    }
});

test('monthly budget displays original subtotals with a dated conversion or an incomplete total', async t => {
    const page = await demoPage(t);
    await signIn(page, 'owner-b');
    for (const [month, display] of [['2026-11', /14000₽/], ['2026-10', /Неполныйитогв₽/]]) {
        await page.goto('/months/' + month + '?edit=true');
        const income = page.locator('#actual-income').locator('..');
        const details = income.locator('details');
        if (await details.getAttribute('open') === null) await details.locator('summary').click();
        await income.locator('#income').fill('0');
        await income.locator('[name="income-USD"]').fill('100');
        await income.locator('[name="income-EUR"]').fill('50.00');
        await page.getByRole('button', { name: 'Сохранить', exact: true }).first().click();
        await page.locator('#save-success').waitFor();
        const amount = compact(await page.locator('#actual-income').innerText());
        assert.match(amount, display);
        assert.match(amount, /100USD/);
        assert.match(amount, /50\.00EUR/);
    }
});
