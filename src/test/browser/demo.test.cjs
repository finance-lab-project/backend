const assert = require('node:assert/strict');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

for (const mobile of [false, true]) {
    test('synthetic owner can open the March budget on ' + (mobile ? 'phone' : 'desktop'), async t => {
        const page = await demoPage(t, mobile);
        await signIn(page);
        assert.equal(await page.locator('#month-form').isVisible(), true);
    });
}

test('annual report projects the demo category rates through December', async t => {
    const page = await demoPage(t);
    await signIn(page);
    await page.locator('[data-year-report]').click();
    await page.waitForURL('**/years/2027');

    const rubles = text => BigInt(text.replace(/[\s₽]/gu, '').replace('−', '-'));
    const food = page.locator('#year-categories #row-food');
    assert.equal(rubles(await food.locator('.plan').innerText()), 288000n);
    assert.equal(rubles(await food.locator('.actual').innerText()), 54000n);
    const plans = await page.locator('#year-categories .plan').allTextContents();
    const total = rubles(await page.locator('#year-planned-spending').innerText());
    assert.equal(total, 720000n);
    assert.equal(plans.reduce((sum, plan) => sum + rubles(plan), 0n), total);
});
