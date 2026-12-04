const assert = require('node:assert/strict');
const test = require('node:test');
const { demoPage, signIn } = require('./fixture.cjs');

async function readSettings(page) {
    await page.goto('/settings');
    return page.locator('#plan-form').evaluate(form => ({
        period: form.dataset.period,
        revision: Number(form.dataset.revision),
        draft: JSON.parse(form.dataset.initial).draft,
        headers: { [form.dataset.csrfHeader]: form.elements._csrf.value },
    }));
}

async function saveSettings(page, settings, draft) {
    const response = await page.request.post('/settings', {
        headers: settings.headers,
        data: { period: settings.period, revision: settings.revision, draft },
    });
    assert.equal(response.status(), 204, 'Save the synthetic plan');
}

async function checkText(locator, expected) {
    assert.equal((await locator.innerText()).replace(/\s+/g, ' ').trim(), expected);
    assert.ok(await locator.isVisible());
    await locator.evaluate(element => element.scrollIntoView({ block: 'center' }));
    const fits = await locator.evaluate(element => {
        const range = document.createRange();
        range.selectNodeContents(element);
        const box = element.getBoundingClientRect();
        return Array.from(range.getClientRects()).every(rect =>
            rect.left >= Math.max(0, box.left) - 1 && rect.right <= Math.min(innerWidth, box.right) + 1 &&
            rect.top >= box.top - 1 && rect.bottom <= box.bottom + 1);
    });
    assert.ok(fits, 'Unclipped text: ' + expected);
}

async function checkPlan(page, capped) {
    await page.goto('/months/2027-03');
    const summary = page.locator('dl[aria-labelledby="investment-plan-heading"]');
    assert.deepEqual(await summary.locator('dt').allTextContents(), capped ? ['Цель', 'По плану'] : ['По плану']);
    assert.equal(await summary.locator('dd').count(), capped ? 2 : 1);
    await checkText(summary.locator('#plan-investments'), capped ? '25 000 ₽' : '40 000 ₽');
    const actual = page.locator('section[aria-labelledby="summary-heading"] div').filter({
        has: page.locator('#actual-contributions'),
    });
    await checkText(actual.locator('dt'), 'Инвестиционные взносы');
    await checkText(actual.locator('#actual-contributions'), '10 000 ₽');
    const savedContributions = page.locator('#summary-heading + dl #actual-contributions');
    assert.equal(await savedContributions.textContent(), '10\u00a0000\u00a0₽');
    if (capped) {
        await checkText(summary.locator('#plan-target'), '40 000 ₽');
        await checkText(page.locator('#investment-shortfall'),
            'После необходимых расходов до инвестиционной цели не хватает 15 000 ₽.');
    } else {
        assert.equal(await page.locator('#plan-target, #investment-shortfall').count(), 0);
    }
    const width = await page.evaluate(() => document.documentElement.scrollWidth);
    assert.ok(width <= page.viewportSize().width, 'The page fits the viewport');
}

for (const mobile of [false, true]) {
    test('monthly investment plan and actual at full and partial funding on ' + (mobile ? 'phone' : 'desktop'), async t => {
        const page = await demoPage(t, mobile);
        await signIn(page);
        await checkPlan(page, false);
        const original = await readSettings(page);
        await saveSettings(page, original, { ...original.draft, income: '65000', targetUnit: 'amount', targetValue: '40000' });
        try {
            await checkPlan(page, true);
        } finally {
            await saveSettings(page, await readSettings(page), original.draft);
        }
    });
}
