const assert = require('node:assert/strict');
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
