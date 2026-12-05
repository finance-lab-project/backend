const assert = require('node:assert/strict');
const test = require('node:test');
const { demoPage } = require('./fixture.cjs');

for (const mobile of [false, true]) {
    test('guest explores the read-only demo on ' + (mobile ? 'phone' : 'desktop'), async t => {
        const page = await demoPage(t, mobile);
        assert.equal((await page.goto('/')).status(), 200);
        const entry = page.locator('a[href="/demo"]');
        await Promise.all([page.waitForURL('**/demo'), mobile ? entry.tap() : entry.click()]);
        for (const section of ['budget', 'investments-demo', 'fire']) {
            const link = page.locator('a[href="#' + section + '"]');
            if (mobile) await link.tap(); else await link.click();
            assert.equal(new URL(page.url()).hash, '#' + section);
            assert.ok(await page.locator('#' + section + ' h2').isVisible());
        }
        assert.equal(await page.locator('main form').count(), 0);
        const login = page.getByRole('link', { name: 'Вход для владельца' });
        await Promise.all([page.waitForURL('**/login'), mobile ? login.tap() : login.click()]);
        assert.ok(await page.locator('#username').isVisible());
        await page.goto('/months/2027-03');
        assert.equal(new URL(page.url()).pathname, '/login');
        assert.ok(await page.locator('#username').isVisible());
    });
}
