const assert = require('node:assert/strict');
const test = require('node:test');
const { demoPage } = require('./fixture.cjs');

async function chooseLanguage(page, language) {
    const picker = page.locator('.language-picker');
    await picker.locator('select').selectOption(language);
    await picker.locator('button').click();
}

test('language selection protects month and settings drafts and follows a successful save', async t => {
    const page = await demoPage(t);
    await page.goto('/login');
    await page.locator('#username').fill('owner-b');
    await page.locator('#password').fill(process.env.BUDGET_OWNER_B_PASSWORD);
    await Promise.all([page.waitForURL('**/months/*'), page.locator('form[action="/login"] button').click()]);

    const month = '/months/2023-09';
    const edit = month + '?edit=true';
    const dialog = page.locator('#unsaved-dialog[open]');
    await page.goto(edit);
    const income = page.locator('#income');
    const dollars = page.locator('[name=income-USD]');
    await page.locator('details').filter({ has: dollars }).locator('summary').click();
    await dollars.fill('12.50');
    await chooseLanguage(page, 'en');
    await dialog.locator('[value=stay][autofocus]').click();
    assert.equal(await dollars.inputValue(), '12.50');
    await income.fill('4123');
    assert.equal(await page.locator('html').getAttribute('lang'), 'ru');

    await chooseLanguage(page, 'en');
    await Promise.all([page.waitForNavigation(), dialog.locator('[value=discard]').click()]);
    assert.equal(await page.locator('html').getAttribute('lang'), 'en');
    assert.equal(new URL(page.url()).search, '?edit=true');
    assert.equal(await income.inputValue(), '');
    assert.equal(await dollars.inputValue(), '');
    assert.equal(await page.locator('details').filter({ has: dollars }).locator('summary').innerText(),
        'Additional amounts in RUB, USD and EUR');
    await income.fill('5123');
    await page.locator('[form=month-form][type=submit]').click();
    await page.locator('#save-success').waitFor();
    await Promise.all([page.waitForNavigation(), chooseLanguage(page, 'ru')]);
    assert.equal(new URL(page.url()).pathname, month);
    assert.equal(new URL(page.url()).search, '');
    assert.equal(await page.locator('html').getAttribute('lang'), 'ru');
    assert.equal((await page.locator('#actual-income').innerText()).replace(/\D/g, ''), '5123');
    assert.equal(await income.count(), 0);

    await page.goto('/settings');
    const original = await income.inputValue();
    const nextIncome = String(Number(original.replace(/\D/g, '')) + 1200);
    await income.fill(nextIncome);
    await chooseLanguage(page, 'en');
    await dialog.locator('[value=stay][autofocus]').click();
    assert.equal((await income.inputValue()).replace(/\D/g, ''), nextIncome);
    await chooseLanguage(page, 'en');
    await Promise.all([page.waitForNavigation(), dialog.locator('[value=discard]').click()]);
    assert.equal(await income.inputValue(), original);
    assert.equal(await page.locator('html').getAttribute('lang'), 'en');
    const plan = page.locator('#plan-form');
    const savedDraft = await plan.evaluate(f => JSON.parse(f.dataset.initial).draft);
    try {
        // The seeded plan stays valid at zero income with no discretionary money to distribute.
        await income.fill('0');
        await chooseLanguage(page, 'ru');
        await Promise.all([page.waitForNavigation(), dialog.locator('[value=save]').click()]);
        assert.equal(new URL(page.url()).pathname, '/settings');
        assert.equal(await page.locator('html').getAttribute('lang'), 'ru');
        assert.equal(await plan.evaluate(f => JSON.parse(f.dataset.initial).draft.income), '0');
    } finally {
        const restored = await plan.evaluate(async (f, draft) => (await fetch(f.action, {
            method: 'POST', headers: {'Content-Type': 'application/json', [f.dataset.csrfHeader]: f.elements._csrf.value},
            body: JSON.stringify({period: f.dataset.period, revision: Number(f.dataset.revision), draft}),
        })).status, savedDraft);
        assert.equal(restored, 204);
    }
});
