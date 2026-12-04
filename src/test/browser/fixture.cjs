const { chromium } = require('playwright-core');

const baseURL = process.env.ACCEPTANCE_BASE_URL;

async function demoPage(t, mobile = false) {
    const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
    t.after(() => browser.close());
    const context = await browser.newContext({
        baseURL,
        viewport: mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 },
        isMobile: mobile,
        hasTouch: mobile,
    });
    return context.newPage();
}

async function signIn(page, owner = 'owner-a', password = owner === 'owner-b'
    ? process.env.BUDGET_OWNER_B_PASSWORD : process.env.BUDGET_OWNER_A_PASSWORD) {
    await page.goto('/months/2027-03');
    await page.locator('#username').fill(owner);
    await page.locator('#password').fill(password);
    await Promise.all([
        page.waitForURL('**/months/2027-03*'),
        page.locator('button[type=submit], form button.primary').first().click(),
    ]);
}

module.exports = { baseURL, demoPage, signIn };
