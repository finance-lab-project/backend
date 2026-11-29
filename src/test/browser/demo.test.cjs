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
