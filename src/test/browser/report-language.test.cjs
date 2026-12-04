const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

async function setLanguage(page, language) {
    const picker = page.locator('.language-picker');
    await picker.locator('select').selectOption(language);
    await Promise.all([page.waitForNavigation(), picker.locator('button').click()]);
    assert.equal(await page.locator('html').getAttribute('lang'), language);
}

test('history shows localized request failures and keeps the unsaved figures', async t => {
    const page = await demoPage(t);
    await signIn(page, 'owner-b');
    const path = '/history/2027-01';
    await page.goto(path);
    const error = page.locator('#request-error');
    const income = page.locator('#history-form [name=income]');
    const save = page.locator('button[form=history-form]');
    try {
        await setLanguage(page, 'en');
        assert.equal(new URL(page.url()).pathname, path);
        await income.fill('23456');
        for (const [status, message] of [
            [403, 'Your session ended. Sign in to your budget in another tab. Your draft is still in the form.'],
            [503, 'The server did not confirm the save. Your draft is still in the form. Try again.'],
            [0, 'The server did not confirm the save. Check your connection and select Save again.'],
        ]) {
            await page.route('**' + path, route => status ? route.fulfill({ status, body: '' }) : route.abort(),
                { times: 1 });
            await save.click();
            await error.filter({ hasText: message }).waitFor();
            assert.equal(await error.innerText(), message);
            assert.equal((await income.inputValue()).replace(/\D/g, ''), '23456');
        }
    } finally {
        await page.goto(path);
        await setLanguage(page, 'ru');
    }
    await page.route('**' + path, route => route.fulfill({ status: 403, body: '' }), { times: 1 });
    await save.click();
    await error.waitFor();
    assert.equal(await error.innerText(), 'Сеанс завершён. Войдите в бюджет в другой вкладке. Черновик остался в форме.');
});

test('switching language on the ledger keeps the account and translates transaction forms and empty states', async t => {
    const page = await demoPage(t);
    await signIn(page, 'owner-b');
    const name = 'Ledger language ' + randomUUID();
    await page.goto('/investments/2027-01');
    const addAccount = page.locator('#add-investment-account');
    await addAccount.locator('[name=name]').fill(name);
    await addAccount.locator('button[type=submit]').click();
    await page.locator('.investment-account').filter({ hasText: name }).locator('[data-investment-ledger]').click();
    const path = new URL(page.url()).pathname;
    assert.match(path, /^\/investments\/2027-01\/accounts\/[1-9]\d*\/ledger$/);
    try {
        await setLanguage(page, 'en');
        assert.equal(new URL(page.url()).pathname, path);
        assert.equal(await page.locator('#investment-ledger h1').innerText(), 'Transactions · ' + name);
        assert.equal(await page.locator('[aria-labelledby=transaction-history] p').innerText(), 'No transactions yet.');
        const quotes = page.locator('#market-valuations [role=status]');
        await quotes.filter({ hasText: 'No open positions.' }).waitFor();
        const opening = page.locator('#opening-form');
        await opening.getByLabel('Position date').fill('2026-11-01');
        await opening.getByLabel('Value, ₽').fill('-1');
        await opening.getByRole('button', { name: 'Save opening position' }).click();
        await page.getByRole('alert').filter({ hasText: 'Enter a nonnegative opening value.' }).waitFor();
        assert.equal(await opening.getByLabel('Position date').inputValue(), '2026-11-01');
        assert.equal(await page.locator('.language-picker [name=screen]').inputValue(), path);
        const form = page.locator('section[aria-labelledby=add-transaction] form');
        const find = form.getByRole('button', { name: 'Find instrument' });
        await form.getByRole('searchbox').fill('NO-SUCH-INSTRUMENT');
        await find.click();
        await form.getByRole('status').filter({ hasText: 'No instruments found.' }).waitFor();
        await form.getByLabel('Transaction type').selectOption({ label: 'Deposit' });
        await form.getByLabel('Transaction date').fill('2026-11-20');
        const amount = form.getByLabel('Amount', { exact: true });
        await amount.fill('invalid');
        await form.getByRole('button', { name: 'Add', exact: true }).click();
        await page.getByRole('alert').filter({ hasText: 'Check the “Amount” field.' }).waitFor();
        assert.equal(await amount.inputValue(), 'invalid');
        await amount.fill('1200');
        await form.getByRole('button', { name: 'Add', exact: true }).click();
        const entry = page.locator('[data-entry-id]');
        await entry.locator('summary').click();
        assert.match(await entry.locator('summary').innerText(), /Deposit/);
        assert.equal(await entry.locator('summary time').innerText(), 'November 20, 2026');
        assert.equal(await entry.locator('summary time').getAttribute('datetime'), '2026-11-20');
        assert.equal(await entry.getByLabel('Amount', { exact: true }).inputValue(), '1200');
        assert.ok(await entry.getByRole('button', { name: 'Save', exact: true }).isVisible());
    } finally {
        await page.goto(path);
        await setLanguage(page, 'ru');
    }
    assert.equal(new URL(page.url()).pathname, path);
    assert.match(await page.locator('[data-entry-id] summary').innerText(), /Пополнение/);
});
