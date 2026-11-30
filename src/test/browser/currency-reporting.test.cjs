const assert = require('node:assert/strict');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

const compact = text => text.replace(/\s/g, '');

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
