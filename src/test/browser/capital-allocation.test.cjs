const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

test('FIRE allocation reconciles dated holdings and exposes missing risk coverage', async t => {
    const page = await demoPage(t);
    const owner = 'allocation-' + randomUUID();
    const password = randomUUID();
    await page.goto('/register');
    const registration = page.locator('form[action="/register"]');
    await registration.locator('#username').fill(owner);
    await registration.locator('#password').fill(password);
    await registration.locator('[name="privacyNotice"]').check();
    await registration.locator('button[type=submit]').click();
    await page.locator('#recovery-code').waitFor();
    await signIn(page, owner, password);

    await page.goto('/investments/2026-11');
    const accountName = 'Synthetic capital allocation';
    const accountForm = page.locator('#add-investment-account');
    await accountForm.locator('[name="name"]').fill(accountName);
    await accountForm.locator('button[type=submit]').click();
    await page.locator('.investment-account').filter({ hasText: accountName })
        .locator('[data-investment-ledger]').click();
    const ledgerUrl = page.url();

    async function add(type, fields, assetType, transactionUrl = ledgerUrl) {
        const form = page.locator('section[aria-labelledby="add-transaction"] form');
        await form.locator('[name="type"]').selectOption(type);
        for (const [name, value] of Object.entries({ date: '2026-11-25', currency: 'RUB', ...fields })) {
            await form.locator('[name="' + name + '"]').fill(value);
        }
        if (assetType) await form.locator('[name="instrumentType"]').selectOption(assetType);
        const [response] = await Promise.all([
            page.waitForResponse(r => r.request().method() === 'POST' && r.url() === transactionUrl),
            form.locator('button[type=submit]').click(),
        ]);
        assert.equal(response.status(), 302);
        await page.waitForLoadState('domcontentloaded');
    }

    const isin = 'XX0000000033';
    await add('TRANSFER_IN', { amount: '100' });
    await add('BUY', { instrument: isin, units: '1', unitPrice: '40' }, 'fund');
    await add('TRANSFER_IN', { date: '2026-11-26', amount: '1', currency: 'USD' });
    await add('TRANSFER_OUT', { date: '2026-11-27', amount: '1', currency: 'USD' });

    await page.goto('/fire');
    const selection = page.locator('#fire-accounts-form');
    await selection.getByRole('checkbox', { name: accountName }).check();
    await Promise.all([page.waitForNavigation(), selection.locator('button[type=submit]').click()]);

    async function show(date = '2026-12-04') {
        const response = await page.goto('/fire/allocation?date=' + date);
        assert.equal(response.status(), 200);
    }

    const report = page.locator('#capital-map');
    const section = (level, label) => report.locator('section').filter({
        has: page.getByRole('heading', { level, name: label, exact: true }),
    });
    const fund = section(3, isin);
    async function totals(valued, covered) {
        assert.equal(await report.locator('#valued').innerText(), valued + '\u00a0₽');
        assert.equal(await report.locator('#covered').innerText(), covered + '\u00a0₽');
    }
    const direct = { Деньги: 60, Фонды: 40 };
    const underlying = { Деньги: 60, Акции: 30, Облигации: 10 };
    const unmapped = { Деньги: 60, 'Не классифицировано': 40 };

    async function breakdown(label, amounts, covered = 100) {
        const rows = await section(2, label).locator('dl > div').evaluateAll(elements =>
            Object.fromEntries(elements.map(row => [
                row.querySelector('dt').textContent,
                [...row.querySelectorAll('dd span')].map(span => span.textContent),
            ])));
        const expected = Object.fromEntries(Object.entries(amounts).map(([name, amount]) =>
            [name, [amount + '\u00a0₽', (100 * amount / covered).toFixed(2) + '%']]));
        assert.deepEqual(rows, expected);
    }

    await show('2026-11-25');
    await totals(60, 60);
    assert.match(await fund.locator('p').first().innerText(), /Нет цены на дату оценки/);
    assert.equal(await report.getByText('Без оценки в рублях: 1.', { exact: true }).count(), 1);

    await show('2026-11-26');
    await totals(60, 60);
    assert.match(await section(3, 'USD').innerText(), /1 USD\s+Нет курса для пересчёта в рубли/);
    assert.equal(await report.getByText('Без оценки в рублях: 2.', { exact: true }).count(), 1);

    await show();
    await totals(100, 100);
    await breakdown('Во что вложены деньги', unmapped);

    await fund.locator('summary').click();
    const mapping = fund.locator('form');
    for (const [name, value] of Object.entries({
        effective: '2026-12-01', source: 'Synthetic fund disclosure',
        classes: 'equity=75\nbond=25', currencies: 'USD=75\nRUB=25', factors: 'Energy=50',
    })) await mapping.locator('[name="' + name + '"]').fill(value);
    await Promise.all([page.waitForNavigation(), mapping.locator('button[type=submit]').click()]);
    assert.equal(new URL(page.url()).pathname, '/fire/allocation');
    assert.match(await fund.innerText(), /2026-12-01 · Synthetic fund disclosure/);
    await breakdown('Чем я владею', direct);
    await breakdown('Во что вложены деньги', underlying);
    await breakdown('Валюты базовых активов', { RUB: 70, USD: 30 });
    await breakdown('Экономическая экспозиция', { Energy: 20, 'Не классифицировано': 80 });

    await show('2026-11-30');
    await totals(100, 100);
    await breakdown('Во что вложены деньги', unmapped);
    await show();
    await fund.locator('summary').click();
    await mapping.locator('[name="classes"]').fill('equity=75\nbond=26');
    const [invalid] = await Promise.all([
        page.waitForNavigation(),
        mapping.locator('button[type=submit]').click(),
    ]);
    assert.equal(invalid.status(), 422);
    await mapping.getByRole('alert').waitFor();
    await show();
    await breakdown('Во что вложены деньги', underlying);

    await page.goto('/investments/2026-10');
    const monthlyAccount = page.locator('.investment-account').filter({ hasText: accountName });
    await monthlyAccount.locator('[name="closingValue"]').fill('9000');
    await monthlyAccount.locator('[name="creditedIncome"]').fill('0');
    await monthlyAccount.locator('button[type=submit]').click();
    await monthlyAccount.getByRole('status').waitFor();
    assert.equal((await monthlyAccount.locator('[name="closingValue"]').inputValue()).replace(/\s/g, ''), '9000₽');
    await show();
    await totals(100, 100);
    const incomplete = report.getByText('Неполная история операций по счетам: ' + accountName, { exact: false });
    assert.match(await incomplete.innerText(), /Веса риска учитывают только капитал, который можно восстановить по журналу/);
    assert.match(await incomplete.innerText(), /Указанные остатки на конец месяца учитываются отдельно/);

    await page.clock.install({ time: new Date('2026-12-04T12:00:00Z') });
    await page.goto(ledgerUrl);
    const panel = page.locator('#market-valuations');
    const interval = panel.locator('[data-interval]');
    const lastRefresh = panel.locator('[data-manual-refresh] time');
    const quoteRow = panel.locator('[data-positions] li').filter({ hasText: isin });
    const quoteUrl = ledgerUrl + '/valuations';
    await panel.getByRole('status').filter({ hasText: 'Котировки проверены' }).waitFor();
    const [refresh] = await Promise.all([
        page.waitForResponse(r => r.url() === quoteUrl && r.request().method() === 'POST'),
        panel.locator('[data-refresh]').click(),
    ]);
    assert.equal(refresh.status(), 200);
    const snapshot = await refresh.json();
    const succeededAt = refresh.headers()['x-quote-refreshed-at'];
    assert.ok(succeededAt);
    await lastRefresh.filter({ hasText: '(МСК)' }).waitFor();
    // Exercise the ledger's outage presentation. The Maven regression fails the server-side provider.
    await page.route(quoteUrl, route => route.fulfill({ status: 503 }));

    for (const mode of ['0', '1']) {
        await page.goto(ledgerUrl);
        await interval.selectOption(mode);
        for (const [date, covered] of [['2026-12-04', 100], ['2026-12-05', 60]]) {
            await page.clock.setSystemTime(new Date(date + 'T12:00:00Z'));
            await show(date);
            await totals(100, covered);
            assert.match(await fund.locator('p').first().innerText(), /40 RUB\s+2026-11-27/);
            assert.equal(await report.getByText('За пределами окна оценки риска: 1.', { exact: true }).count(),
                covered === 60 ? 1 : 0);
            assert.equal(await fund.locator('[data-outside-window]').count(), covered === 60 ? 1 : 0);
            if (covered === 60) {
                await breakdown('Чем я владею', { Деньги: 60 }, 60);
                await breakdown('Во что вложены деньги', { Деньги: 60 }, 60);
            } else {
                await breakdown('Чем я владею', direct);
            }
            await page.goto(ledgerUrl);
            await panel.getByRole('status').filter({ hasText: 'Не удалось обновить котировки' }).waitFor();
            assert.equal(await interval.inputValue(), mode);
            assert.equal(await lastRefresh.getAttribute('datetime'), succeededAt);
            assert.equal(await lastRefresh.isVisible(), mode === '0');
            const quote = await quoteRow.innerText();
            assert.match(quote, /Дата торгов: 2026-11-27.*Оценка: 40 RUB/);
            assert.equal(quote.includes('Котировка устарела'), mode === '1' && covered === 60);
            if (mode === '0' && covered === 60) {
                const updated = '2026-12-05T12:00:00Z';
                await page.route(quoteUrl, route => route.fulfill({ headers: { 'X-Quote-Refreshed-At': updated },
                    json: snapshot.map(row => ({ ...row, ageDays: 8, stale: true })) }), { times: 1 });
                await panel.locator('[data-refresh]').click();
                await panel.locator('time[datetime="' + updated + '"]').waitFor();
                assert.match(await quoteRow.innerText(), /Дата торгов: 2026-11-27 · Возраст \(дней\): 8/);
                assert.doesNotMatch(await quoteRow.innerText(), /Котировка устарела/);
            }
        }
        await page.clock.setSystemTime(new Date('2026-12-04T12:00:00Z'));
    }

    await page.goto(ledgerUrl);
    await add('TRANSFER_OUT', { date: '2026-12-05', amount: '60' });
    await show('2026-12-05');
    await totals(40, 0);
    assert.match(await fund.locator('p').first().innerText(), /40 RUB\s+2026-11-27/);
    const allocations = await report.locator('section dl').allTextContents();
    assert.doesNotMatch(allocations.join(' '), /\d\s*%/);

    await page.goto(ledgerUrl);
    // The capital report combines dated aliases even though the ledger quote panel groups by entered symbol.
    await add('BUY', { date: '2026-11-23', instrument: 'DEMOF', units: '1', unitPrice: '40' }, 'fund');
    await add('SELL', { date: '2026-11-24', instrument: isin, units: '1', unitPrice: '40' }, 'fund');
    await add('SELL', { instrument: isin, units: '0.5', unitPrice: '40' }, 'fund');
    await add('BUY', { instrument: 'DEMOF', units: '0.5', unitPrice: '40' }, 'fund');
    await show('2026-11-24');
    await totals(0, 0);
    assert.equal(await report.getByRole('heading', { level: 3 }).count(), 0);
    await show();
    await totals(100, 100);
    assert.equal(await fund.count(), 1);
    assert.equal(await report.getByRole('heading', { level: 3, name: 'DEMOF', exact: true }).count(), 0);
    await breakdown('Чем я владею', direct);

    await page.goto(ledgerUrl);
    await add('BUY', { date: '2026-11-21', instrument: 'REUSED', units: '1', unitPrice: '40' });
    await add('SELL', { date: '2026-11-22', instrument: 'REUSED', units: '1', unitPrice: '40' });
    await show('2026-11-22');
    await totals(0, 0);
    assert.equal(await report.getByText('Без оценки в рублях: 2.', { exact: true }).count(), 1);
    assert.equal(await section(3, 'REUSED').count(), 2);

    await page.goto('/investments/2026-11');
    const dividendAccountName = 'Dividend-only portfolio';
    await accountForm.locator('[name="name"]').fill(dividendAccountName);
    await accountForm.locator('button[type=submit]').click();
    const dividendAccount = page.locator('.investment-account').filter({ hasText: dividendAccountName });
    await dividendAccount.locator('[name="closingValue"]').fill('9000');
    await dividendAccount.locator('[name="creditedIncome"]').fill('10');
    await dividendAccount.locator('button[type=submit]').click();
    await dividendAccount.getByRole('status').waitFor();
    assert.equal((await dividendAccount.locator('[name="closingValue"]').inputValue()).replace(/\s/g, ''), '9000₽');
    await dividendAccount.locator('[data-investment-ledger]').click();
    await add('DIVIDEND', { date: '2026-11-05', instrument: isin, amount: '10' }, undefined, page.url());

    await page.goto('/fire');
    await selection.getByRole('checkbox', { name: accountName }).uncheck();
    await selection.getByRole('checkbox', { name: dividendAccountName }).check();
    await Promise.all([page.waitForNavigation(), selection.locator('button[type=submit]').click()]);
    await show('2026-11-30');
    await totals(10, 10);
    await breakdown('Чем я владею', { Деньги: 10 }, 10);
    await breakdown('Во что вложены деньги', { Деньги: 10 }, 10);
    assert.equal(await report.getByText('Неполная история операций по счетам: ' + dividendAccountName).count(), 1);

    await page.goto('/investments/2026-11');
    const closedAccountName = 'Closed equity position';
    await accountForm.locator('[name="name"]').fill(closedAccountName);
    await accountForm.locator('button[type=submit]').click();
    await page.locator('.investment-account').filter({ hasText: closedAccountName })
        .locator('[data-investment-ledger]').click();
    const closedLedgerUrl = page.url();
    const closedTrade = { instrument: isin, units: '1', unitPrice: '40' };
    await add('BUY', closedTrade, 'equity', closedLedgerUrl);
    await add('SELL', { ...closedTrade, date: '2026-11-26' }, 'equity', closedLedgerUrl);

    await page.goto('/fire');
    await selection.getByRole('checkbox', { name: dividendAccountName }).uncheck();
    await selection.getByRole('checkbox', { name: accountName }).check();
    await selection.getByRole('checkbox', { name: closedAccountName }).check();
    await Promise.all([page.waitForNavigation(), selection.locator('button[type=submit]').click()]);
    await show();
    await totals(100, 100);
    await breakdown('Чем я владею', direct);
    await breakdown('Во что вложены деньги', underlying);
});
