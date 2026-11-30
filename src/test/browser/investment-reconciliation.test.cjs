const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

test('ledger transition counts a reinvested coupon once and excludes both legs of a transfer', async t => {
    const page = await demoPage(t);
    await signIn(page, 'owner-b');

    const money = async selector => (await page.locator(selector).innerText()).replace(/\s/g, '');
    const fill = async (form, fields) => {
        for (const [name, value] of Object.entries(fields)) {
            await form.locator('[name="' + name + '"]').fill(value);
        }
        await form.locator('button[type="submit"]').click();
    };
    const addEntry = async (type, fields) => {
        const entries = page.locator('[data-entry-id]');
        const count = await entries.count();
        const form = page.locator('section[aria-labelledby="add-transaction"] form');
        await form.locator('[name="type"]').selectOption(type);
        await fill(form, fields);
        await entries.nth(count).waitFor();
    };

    // The hosted browser suites share owner-b. Give its other accounts an explicit
    // zero February snapshot so this scenario can check the complete portfolio total.
    await page.goto('/investments/2027-02');
    for (const form of await page.locator('.investment-account').all()) {
        await fill(form, { closingValue: '0', creditedIncome: '0' });
        await form.getByRole('status').waitFor();
    }

    const budgetIncome = '123456₽';
    const contributions = '7500₽';
    await page.goto('/months/2027-02?edit=true');
    await page.locator('#month-form [name="income"]').fill('123456');
    await page.locator('#month-form [name="contributions"]').fill('7500');
    await page.locator('button[form="month-form"]').click();
    await page.locator('#save-success').waitFor();
    assert.equal(await money('#actual-income'), budgetIncome);
    assert.equal(await money('#actual-contributions'), contributions);

    const name = 'Synthetic transition ' + randomUUID();
    const destinationName = 'Synthetic transfer destination ' + randomUUID();
    await page.goto('/investments/2027-01');
    await fill(page.locator('#add-investment-account'), { name });
    const account = page.locator('.investment-account').filter({ hasText: name });
    await fill(account, { closingValue: '50000', creditedIncome: '700' });
    await account.getByRole('status').waitFor();

    await page.goto('/investments/2027-02');
    await fill(page.locator('#add-investment-account'), { name: destinationName });
    const destination = page.locator('.investment-account').filter({ hasText: destinationName });
    await account.locator('[data-investment-ledger]').click();
    await fill(page.locator('#opening-form'), { openingDate: '2027-02-15', openingValue: '52000' });
    await page.waitForURL('**/ledger#opening-position');
    const transfer = { date: '2027-02-18', amount: '9000' };
    await addEntry('COUPON', { date: '2027-01-31', amount: '700' });
    await addEntry('COUPON', { date: '2027-02-16', amount: '300' });
    await addEntry('BUY', { date: '2027-02-16', instrument: 'TEST-A', units: '1', unitPrice: '300' });
    await addEntry('TRANSFER_OUT', transfer);
    await page.reload();
    assert.equal(await page.locator('#opening-form [name="openingDate"]').inputValue(), '2027-02-15');

    await page.goto('/investments/2027-02');
    await destination.locator('[data-investment-ledger]').click();
    await addEntry('TRANSFER_IN', transfer);
    // Give the receiving account known income while keeping both accounts on ledger-derived totals.
    await addEntry('INTEREST', { date: '2027-02-19', amount: '40' });

    await page.goto('/investments/2027-02');
    assert.equal(await money('#portfolio-income'), '340₽');
    assert.equal(await money('#budget-contributions'), contributions);
    assert.match(await account.locator('[data-ledger-income]').innerText(), /·\s*300\s*₽$/);
    assert.match(await destination.locator('[data-ledger-income]').innerText(), /·\s*40\s*₽$/);
    await page.goto('/investments/2027-01');
    assert.equal((await account.locator('[name="closingValue"]').inputValue()).replace(/\s/g, ''), '50000₽');
    assert.equal((await account.locator('[name="creditedIncome"]').inputValue()).replace(/\s/g, ''), '700₽');

    await page.goto('/months/2027-02');
    assert.equal(await money('#actual-income'), budgetIncome);
    assert.equal(await money('#actual-contributions'), contributions);

    await page.goto('/fire');
    const selection = page.locator('#fire-accounts-form');
    const checked = selection.locator('input[type=checkbox]:checked');
    while (await checked.count()) await checked.first().uncheck();
    await selection.getByRole('checkbox', { name, exact: true }).check();
    await selection.getByRole('checkbox', { name: destinationName, exact: true }).check();
    await selection.locator('button[type="submit"]').click();
    await page.locator('#fire > [role="status"]').waitFor();
    await fill(page.locator('#income-goal-form'), { amount: '1000' });
    await page.locator('#fire > [role="status"]').waitFor();
    assert.equal(await money('#income-total'), '1040₽');
    assert.equal(await page.locator('#income-average, #income-percentage').count(), 0);
    await page.locator('#income-gaps a[href="/investments/2027-02"]').waitFor();

    await page.goto('/investments/2027-02');
    await fill(destination, { closingValue: '10000', creditedIncome: '40' });
    await destination.getByRole('status').waitFor();
    assert.equal(await money('#portfolio-value'), '62000₽');

    // The closing snapshot includes the 300 ₽ coupon and 25 ₽ of other income.
    await fill(account, { closingValue: '53000', creditedIncome: '325' });
    await account.getByRole('status').waitFor();
    await page.reload();
    assert.equal(await money('#portfolio-value'), '63000₽');
    assert.equal(await money('#portfolio-income'), '365₽');
    assert.equal(await money('#budget-contributions'), contributions);

    await page.goto('/fire');
    assert.equal(await money('#fire-capital'), '63000₽');
    assert.equal(await money('#income-total'), '1065₽');
    assert.equal(await money('#income-average'), '365₽');
    assert.equal(await money('#income-percentage'), '36,5%');

    await page.goto('/months/2027-02');
    assert.equal(await money('#actual-income'), budgetIncome);
    assert.equal(await money('#actual-contributions'), contributions);
});
