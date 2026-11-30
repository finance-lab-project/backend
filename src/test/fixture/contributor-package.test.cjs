const assert = require('node:assert/strict');
const test = require('node:test');
const { demoPage } = require('../browser/fixture.cjs');

for (const [owner, password] of [
    ['owner-a', process.env.BUDGET_OWNER_A_PASSWORD],
    ['owner-b', process.env.BUDGET_OWNER_B_PASSWORD],
]) {
    test(`packaged fixture signs in ${owner} to an empty budget`, async t => {
        const page = await demoPage(t);
        await page.goto('/login');
        await page.locator('#username').fill(owner);
        await page.locator('#password').fill(password);
        await Promise.all([
            page.waitForURL(url => /^\/months\/\d{4}-\d{2}$/.test(url.pathname)),
            page.locator('form[action="/login"] button').click(),
        ]);
        assert.match(await page.locator('main').innerText(), /План пока не задан/u);
        for (const id of ['actual-income', 'actual-contributions']) {
            assert.match(await page.locator('#' + id).innerText(), /^0\s*₽$/u);
        }
    });
}
