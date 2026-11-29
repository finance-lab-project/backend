const assert = require('node:assert/strict');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

const rubles = text => BigInt(text.replace(/[\s₽]/gu, '').replace('−', '-'));

for (const mobile of [false, true]) {
    test('budget summary compares annual spending and links to source months on ' +
        (mobile ? 'mobile' : 'desktop'), async t => {
        const page = await demoPage(t, mobile);
        await signIn(page);
        await page.goto('/years/2027');

        const actualTotal = page.locator('#year-spending');
        assert.ok(await actualTotal.isVisible(), 'actual spending total is visible');
        const bounds = await actualTotal.boundingBox();
        const viewport = page.viewportSize();
        assert.ok(bounds.x >= 0 && bounds.y >= 0 &&
            bounds.x + bounds.width <= viewport.width &&
            bounds.y + bounds.height <= viewport.height,
        'actual spending total fits in the initial viewport');
        const fontSize = locator => locator.evaluate(el => parseFloat(getComputedStyle(el).fontSize));
        const actualSize = await fontSize(actualTotal);
        for (const selector of ['#year-planned-spending', '#year-spending-deviation span']) {
            assert.ok(actualSize > await fontSize(page.locator(selector)),
                'actual spending uses larger text than ' + selector);
        }

        const amount = async selector => rubles(await page.locator(selector).innerText());
        const spending = await amount('#year-spending');
        const plan = await amount('#year-planned-spending');
        assert.equal(spending, 131000n);
        assert.equal(await amount('#year-spending-deviation'), spending - plan);
        const food = '#year-categories #row-food';
        const foodActual = await amount(food + ' .actual');
        assert.equal(foodActual, 54000n);
        assert.equal(await amount(food + ' .deviation'), foodActual - await amount(food + ' .plan'));
        for (const cell of ['.plan', '.actual', '.deviation']) {
            assert.equal(await page.locator(food + ' ' + cell).evaluate(el => getComputedStyle(el).textAlign), 'right');
        }
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));

        assert.equal(await page.locator('#average-period').innerText(), 'Март 2026 — Февраль 2027');
        const months = page.locator('#average-months a');
        assert.deepEqual(await months.evaluateAll(links => links.map(link => link.pathname)), [
            ...Array.from({ length: 10 }, (_, i) => '/months/2026-' + String(i + 3).padStart(2, '0')),
            '/months/2027-01', '/months/2027-02',
        ]);
        await Promise.all([page.waitForURL('**/months/2026-03'), months.first().click()]);
        await page.goBack();

        await page.locator('a[href="#months-heading"]').click();
        const march = page.locator('#year-months a[href="/months/2027-03"]');
        await Promise.all([page.waitForURL('**/months/2027-03'), march.click()]);
        assert.ok(await page.locator('#month-form').isVisible());
    });
}
