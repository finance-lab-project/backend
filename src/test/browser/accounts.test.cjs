const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const test = require('node:test');
const { demoPage } = require('./fixture.cjs');

const month = '/months/2027-03';
const investments = '/investments/2027-03';
const initialPassword = 'Synthetic-initial-password';
const newPassword = 'Synthetic-recovered-password';
const rubleAmount = value => Number(value.replace(/[\s₽]/gu, ''));
const amount = async locator => rubleAmount(await locator.innerText());

async function register(page, username) {
    await page.goto('/login');
    await page.locator('main a[href="/register"]').click();
    assert.equal(await page.locator('main a[href="/privacy"]').count(), 1);
    await page.locator('#username').fill(username);
    await page.locator('#password').fill(initialPassword);
    await page.locator('[name="privacyNotice"]').check();
    await page.locator('form[action="/register"] button').click();
    const code = await page.locator('#recovery-code').innerText();
    assert.match(code, /^[A-Za-z0-9_-]{43}$/);
    return code;
}

async function login(page, username, password, accepted = true) {
    await page.goto('/login');
    await page.locator('#username').fill(username);
    await page.locator('#password').fill(password);
    await Promise.all([
        page.waitForURL(url => accepted ? url.pathname === month : url.search === '?error'),
        page.locator('form[action="/login"] button').click(),
    ]);
}

async function sessionCookie(page) {
    const cookies = await page.context().cookies();
    const session = cookies.find(cookie => cookie.name === 'JSESSIONID');
    assert.ok(session, 'expected a session cookie');
    assert.equal(session.httpOnly, true);
    return session.value;
}

async function editBudget(page, income) {
    await page.goto(month + '?edit=true');
    await page.locator('#income').fill(String(income));
    await page.locator('button[form="month-form"]').click();
    await page.locator('#save-success').waitFor();
    assert.equal(await amount(page.locator('#actual-income')), income);
}

async function editInvestment(page, name, value) {
    await page.goto(investments);
    const form = page.locator('#add-investment-account');
    await form.locator('[name="name"]').fill(name);
    await form.locator('button').click();
    const account = page.locator('.investment-account').filter({ hasText: name });
    await account.locator('[name="closingValue"]').fill(String(value));
    await account.locator('[name="creditedIncome"]').fill('0');
    await account.locator('button[type="submit"]').click();
    await account.getByRole('status').waitFor();
    return account.locator('a[href$="/ledger"]').getAttribute('href');
}

async function editFire(page, goal) {
    await page.goto('/fire');
    const form = page.locator('#capital-goal-form');
    await form.locator('[name="amount"]').fill(String(goal));
    await Promise.all([page.waitForNavigation(), form.locator('button').click()]);
    assert.equal(await amount(page.locator('#capital-target')), goal);
}

async function prepareRecovery(page, code, password) {
    await page.goto('/recover');
    await page.locator('#code').fill(code);
    await page.locator('#password').fill(password);
}

async function submitRecovery(page) {
    await Promise.all([page.waitForNavigation(), page.locator('form[action="/recover"] button').click()]);
}

async function recover(page, code, password) {
    await prepareRecovery(page, code, password);
    await submitRecovery(page);
}

test('registration, owner-scoped edits and single-use recovery', async t => {
    const first = await demoPage(t);
    const second = await demoPage(t);
    const recovery = await demoPage(t);
    const usernameA = 'sprint-a-' + randomUUID();
    const usernameB = 'sprint-b-' + randomUUID();

    await recovery.goto('/register');
    const registration = recovery.locator('form[action="/register"]');
    const csrf = await registration.locator('[name="_csrf"]').inputValue();
    const unacknowledged = await recovery.request.post('/register', {
        form: { _csrf: csrf, username: usernameA, password: initialPassword },
    });
    assert.match(await unacknowledged.text(), /Подтвердите ознакомление/u);
    const currentNotice = await registration.locator('[name="privacyNotice"]').inputValue();
    const noCsrf = await recovery.request.post('/register', {
        form: { username: usernameA, password: initialPassword, privacyNotice: currentNotice },
    });
    assert.equal(noCsrf.status(), 403);

    const codeA = await register(first, usernameA);
    const anonymousSession = await sessionCookie(first);
    await login(first, usernameA.toUpperCase(), initialPassword);
    assert.notEqual(await sessionCookie(first), anonymousSession);
    assert.equal(await amount(first.locator('#actual-income')), 0);
    await editBudget(first, 42001);
    const ledgerA = await editInvestment(first, 'Synthetic account A', 12500);
    await editFire(first, 53001);
    assert.ok((await first.goto(ledgerA)).ok());

    await register(second, usernameB);
    await login(second, usernameB, initialPassword);
    assert.equal(await amount(second.locator('#actual-income')), 0);
    await second.goto(investments);
    assert.equal(await second.locator('.investment-account').count(), 0);
    const accountCsrf = await second.locator('#add-investment-account [name="_csrf"]').inputValue();
    const foreignEdit = await second.request.post(ledgerA.replace(/\/ledger$/, ''), {
        form: { _csrf: accountCsrf, closingValue: '99999', creditedIncome: '0' },
    });
    assert.equal(foreignEdit.status(), 404);
    assert.equal((await second.goto(ledgerA)).status(), 404);
    await second.goto('/fire');
    assert.equal(await second.locator('#capital-target').innerText(), 'Цель не задана');
    assert.equal(await second.getByText('Synthetic account A', { exact: true }).count(), 0);

    await editBudget(second, 42002);
    const ledgerB = await editInvestment(second, 'Synthetic account B', 22500);
    await editFire(second, 53002);
    assert.equal((await first.goto(ledgerB)).status(), 404);

    const writeSession = await demoPage(t);
    await login(writeSession, usernameA, initialPassword);
    assert.notEqual(await sessionCookie(writeSession), await sessionCookie(first));
    assert.equal(await amount(writeSession.locator('#actual-income')), 42001);
    await writeSession.goto('/fire');
    const goalForm = writeSession.locator('#capital-goal-form');
    const goalPath = await goalForm.getAttribute('action');
    const staleCsrf = await goalForm.locator('[name="_csrf"]').inputValue();
    await recover(recovery, codeA, newPassword);

    const staleRead = await first.request.get(month, { maxRedirects: 0 });
    assert.equal(staleRead.status(), 302);
    assert.equal(new URL(staleRead.headers().location, staleRead.url()).pathname, '/login');
    const staleWrite = await writeSession.request.post(goalPath, {
        form: { _csrf: staleCsrf, amount: '99999' },
        maxRedirects: 0,
    });
    assert.equal(staleWrite.status(), 403);

    const replacement = await recovery.locator('#recovery-code').innerText();
    assert.match(replacement, /^[A-Za-z0-9_-]{43}$/);
    assert.notEqual(replacement, codeA);
    await recover(recovery, codeA, 'Synthetic-rejected-password');
    assert.match(await recovery.locator('main [role="alert"]').innerText(), /уже использован/u);

    await second.goto(month);
    assert.equal(await amount(second.locator('#actual-income')), 42002);
    await second.goto(investments);
    const accountB = second.locator('.investment-account');
    assert.equal(await accountB.count(), 1);
    assert.match(await accountB.innerText(), /Synthetic account B/);
    assert.equal(rubleAmount(await accountB.locator('[name="closingValue"]').inputValue()), 22500);
    await second.goto('/fire');
    assert.equal(await amount(second.locator('#capital-target')), 53002);
    assert.equal((await second.goto(ledgerA)).status(), 404);

    await login(first, usernameA, initialPassword, false);
    await login(first, usernameA, newPassword);
    assert.equal(await amount(first.locator('#actual-income')), 42001);
    await first.goto(investments);
    assert.equal(await first.locator('.investment-account').count(), 1);
    assert.match(await first.locator('.investment-account').innerText(), /Synthetic account A/);
    const closingValue = await first.locator('.investment-account [name="closingValue"]').inputValue();
    assert.equal(rubleAmount(closingValue), 12500);
    await first.goto('/fire');
    assert.equal(await amount(first.locator('#capital-target')), 53001);

    await Promise.all([
        first.waitForURL('**/login'),
        first.getByRole('button', { name: 'Выйти' }).click(),
    ]);
    for (const path of [month, investments, '/fire']) {
        await first.goto(path);
        assert.equal(new URL(first.url()).pathname, '/login');
    }
});

test('concurrent recovery accepts one password and issues a single-use replacement code', async t => {
    const first = await demoPage(t);
    const second = await demoPage(t);
    const username = 'sprint-recovery-' + randomUUID();
    const code = await register(first, username);
    const attempts = [
        { page: first, password: 'Synthetic-concurrent-first' },
        { page: second, password: 'Synthetic-concurrent-second' },
    ];
    await Promise.all(attempts.map(({ page, password }) => prepareRecovery(page, code, password)));
    assert.notEqual(await sessionCookie(first), await sessionCookie(second));
    await Promise.all(attempts.map(({ page }) => submitRecovery(page)));

    const successes = [];
    for (const { page, password } of attempts) {
        const result = page.locator('#recovery-code');
        if (await result.count()) {
            successes.push({ password, replacement: await result.innerText() });
        } else {
            assert.match(await page.locator('main [role="alert"]').innerText(), /уже использован/u);
        }
    }
    assert.equal(successes.length, 1);
    const [{ password: winningPassword, replacement }] = successes;
    assert.match(replacement, /^[A-Za-z0-9_-]{43}$/);
    assert.notEqual(replacement, code);
    for (const { page, password } of attempts) {
        await login(page, username, password, password === winningPassword);
    }

    await recover(first, replacement, newPassword);
    const nextCode = await first.locator('#recovery-code').innerText();
    assert.match(nextCode, /^[A-Za-z0-9_-]{43}$/);
    assert.notEqual(nextCode, replacement);
    await recover(second, replacement, 'Synthetic-replay-password');
    assert.equal(await second.locator('#recovery-code').count(), 0);
    assert.match(await second.locator('main [role="alert"]').innerText(), /уже использован/u);
    await login(first, username, newPassword);
});

test('profile language follows each owner across fresh browser sessions', async t => {
    const first = await demoPage(t);
    const second = await demoPage(t, true);
    const firstAgain = await demoPage(t);
    const secondAgain = await demoPage(t);
    const usernameA = 'profile-a-' + randomUUID();
    const usernameB = 'profile-b-' + randomUUID();

    await first.goto('/profile');
    assert.equal(new URL(first.url()).pathname, '/login');
    assert.equal(await first.locator('a[href="/profile"]').count(), 0);
    await register(first, usernameA);
    await register(second, usernameB);
    await login(first, usernameA, initialPassword);
    await login(second, usernameB, initialPassword);

    async function assertProfile(page, username, language) {
        assert.equal(new URL(page.url()).pathname, '/profile');
        assert.equal(await page.locator('html').getAttribute('lang'), language);
        assert.equal(await page.locator('h1').innerText(), language === 'en' ? 'Profile' : 'Профиль');
        assert.equal(await page.locator('#profile-username').innerText(), username);
        assert.equal(await page.locator('#interface-language').inputValue(), language);
        assert.equal(await page.locator('main form').count(), 1);
        assert.equal(await page.locator('main form').getAttribute('action'), '/language');
        // Check the entire page, including shared navigation, account actions and footer.
        assert.deepEqual(await page.locator('form').evaluateAll(forms =>
            forms.map(form => form.getAttribute('action')).sort()), ['/language', '/logout']);
        assert.deepEqual(await page.locator('a[href], area[href], [role="link"]').evaluateAll(links =>
            links.map(link => link.getAttribute('href')).sort()), ['/', '/fire', '/investments', '/privacy']);
        assert.equal(await page.locator(
            'button, input:not([type="hidden"]), select, textarea, [role="button"], summary'
        ).count(), 3, 'expected only sign-out and the language picker controls');
    }

    async function applyLanguage(page, language) {
        await page.locator('#interface-language').selectOption(language);
        await Promise.all([
            page.waitForNavigation(),
            page.locator('form[action="/language"] button').click(),
        ]);
    }

    await first.getByRole('link', { name: 'Профиль', exact: true }).click();
    await assertProfile(first, usernameA, 'ru');
    await second.getByRole('link', { name: 'Профиль', exact: true }).click();
    await assertProfile(second, usernameB, 'ru');

    // Give both accounts an explicit preference and change A after B has saved.
    await applyLanguage(second, 'en');
    await assertProfile(second, usernameB, 'en');
    await applyLanguage(first, 'en');
    await assertProfile(first, usernameA, 'en');
    await applyLanguage(first, 'ru');
    await assertProfile(first, usernameA, 'ru');

    // A missing Russian preference would fall back to English in this browser.
    await firstAgain.goto('/login');
    await applyLanguage(firstAgain, 'en');
    assert.equal(new URL(firstAgain.url()).pathname, '/login');
    assert.equal(await firstAgain.locator('html').getAttribute('lang'), 'en');
    await login(firstAgain, usernameA, initialPassword);
    await login(secondAgain, usernameB, initialPassword);
    for (const [page, username, language, label] of [
        [firstAgain, usernameA, 'ru', 'Профиль'],
        [secondAgain, usernameB, 'en', 'Profile'],
    ]) {
        assert.equal(await page.locator('html').getAttribute('lang'), language);
        await page.getByRole('link', { name: label, exact: true }).click();
        await assertProfile(page, username, language);
    }

    await secondAgain.goto(month);
    await secondAgain.locator('.budget-nav a[href="/settings"]').click();
    assert.equal(new URL(secondAgain.url()).pathname, '/settings');
    assert.equal(await secondAgain.locator('#plan-form h1').innerText(), 'Plan settings');
});

test('calculates a dated scenario from the signed-in owner’s selected account', async t => {
    const page = await demoPage(t);
    const username = 'fire-' + randomUUID();
    await register(page, username);
    await login(page, username, initialPassword);
    await editInvestment(page, 'Projection balance', 100);
    await page.goto('/fire');
    const selection = page.locator('#fire-accounts-form');
    await selection.getByLabel('Projection balance').check();
    await Promise.all([page.waitForNavigation(), selection.locator('button[type=submit]').click()]);
    assert.equal(await amount(page.locator('#fire-capital')), 100);
    assert.equal(await page.locator('#observation-month time').getAttribute('datetime'), '2027-03');
    assert.equal(await page.locator('#capital-target').innerText(), 'Цель не задана');
    const missing = page.getByText('Для расчёта задайте цель и заполните остатки всех выбранных счетов за месяц оценки.',
            { exact: true });
    const form = page.locator('form[data-fire-scenario]');
    assert.equal(await missing.isVisible(), true);
    assert.equal(await form.isVisible(), false);

    await editFire(page, 220);
    const basis = form.getByText('За Март 2027 капитал составляет 100 ₽, цель — 220 ₽. '
            + 'Все суммы выражены в покупательной способности этого месяца.', { exact: true });
    await basis.waitFor({ state: 'visible' });
    await form.locator('[name=target]').fill('2028-03');
    await form.locator('[name=contribution]').fill('10');
    await form.locator('[name=nominal]').fill('0');
    await form.locator('[name=inflation]').fill('0');
    await form.locator('button[type=submit]').click();
    assert.equal(await form.locator('[data-reached]').innerText(), '2028-03');
    const currency = new Intl.NumberFormat('ru', { style: 'currency', currency: 'RUB' });
    async function assertScenarioAmounts(projected, required) {
        for (const [selector, expected] of [['[data-projected]', projected], ['[data-required]', required]]) {
            assert.equal((await form.locator(selector).textContent()).replace(/\s/gu, ''),
                    currency.format(expected).replace(/\s/gu, ''));
        }
    }
    await assertScenarioAmounts(220, 10);

    const submitScenario = form.locator('button[type=submit]');
    const results = form.locator('[data-results]');
    for (const [name, value] of Object.entries({
        target: '2028-03', contribution: '10', nominal: '0', inflation: '0',
    })) {
        const assumption = form.locator(`[name=${name}]`);
        await assumption.fill('');
        await submitScenario.click();
        assert.equal(await results.isVisible(), false, `projection with blank ${name}`);

        await assumption.fill(value);
        await submitScenario.click();
        assert.equal(await results.isVisible(), true, `projection after restoring ${name}`);
    }

    await form.locator('[name=nominal]').fill('21');
    await form.locator('[name=inflation]').fill('10');
    await form.locator('button[type=submit]').click();
    assert.equal(await form.locator('[data-results]').isVisible(), true);
    assert.equal(await form.locator('[data-reached]').innerText(), '2028-02');
    await assertScenarioAmounts(235.41, 8.77);
    assert.equal(new URL(page.url()).search, '');

    const pageErrors = [];
    const recordPageError = error => pageErrors.push(error.message);
    page.on('pageerror', recordPageError);
    for (const nominal of ['1e-9999999999999999', '-1e-400']) {
        await form.locator('[name=nominal]').fill(nominal);
        await form.locator('button[type=submit]').click();
        const error = form.locator('[data-error]');
        await error.waitFor({ state: 'visible' });
        assert.match(await error.innerText(), /1e−324%/u);
        assert.equal(await form.locator('[data-results]').isVisible(), false);
    }
    assert.deepEqual(pageErrors, []);
    page.off('pageerror', recordPageError);

    await form.locator('[name=nominal]').fill('0');
    await form.locator('[name=inflation]').fill('0');
    await form.locator('[name=contribution]').fill('0');
    await form.locator('button[type=submit]').click();
    const reached = form.locator('[data-reached]');
    assert.equal(await reached.isVisible(), true);
    assert.equal(await reached.innerText(), 'Цель недостижима при этих условиях');

    await editFire(page, 150);
    await form.locator('[name=target]').fill('2028-03');
    await form.locator('[name=contribution]').fill('0');
    await form.locator('[name=nominal]').fill('50');
    await form.locator('[name=inflation]').fill('0');
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2028-03');
    await assertScenarioAmounts(150, 0);
    await form.locator('[name=nominal]').fill('49.' + '9'.repeat(68));
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2028-04');
    assert.equal((await form.locator('[data-required]').textContent()).replace(/\s/gu, ''),
            '<' + currency.format(0.01).replace(/\s/gu, ''));

    await form.locator('[name=target]').fill('2027-04');
    await form.locator('[name=nominal]').fill('12874.6337890625');
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2027-04');
    await assertScenarioAmounts(150, 0);

    await form.locator('[name=nominal]').fill('12874.6337890624' + '9'.repeat(63));
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2027-05');
    assert.equal((await form.locator('[data-required]').textContent()).replace(/\s/gu, ''),
            '<' + currency.format(0.01).replace(/\s/gu, ''));

    await editFire(page, 160);
    await form.locator('[name=target]').fill('2027-04');
    await form.locator('[name=contribution]').fill('10');
    await form.locator('[name=inflation]').fill('0');
    await form.locator('[name=nominal]').fill('12874.6337890625');
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2027-04');
    await form.locator('[name=nominal]').fill('12874.6337890624' + '9'.repeat(63));
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2027-05');

    await editFire(page, 225);
    await form.locator('[name=target]').fill('2027-05');
    await form.locator('[name=contribution]').fill('0');
    await form.locator('[name=inflation]').fill('0');
    await form.locator('[name=nominal]').fill('12874.6337890625');
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2027-05');
    await assertScenarioAmounts(225, 0);

    await form.locator('[name=nominal]').fill('12874.6337890624' + '9'.repeat(63));
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2027-06');
    assert.equal((await form.locator('[data-required]').textContent()).replace(/\s/gu, ''),
            '<' + currency.format(0.01).replace(/\s/gu, ''));

    await editFire(page, 113);
    await form.locator('[name=target]').fill('2028-03');
    await form.locator('[name=contribution]').fill('0');
    await form.locator('[name=nominal]').fill('13');
    await form.locator('[name=inflation]').fill('0');
    await form.locator('button[type=submit]').click();
    assert.equal(await reached.innerText(), '2028-03');
    await assertScenarioAmounts(113, 0);

    await editFire(page, 120);
    await form.locator('[name=target]').fill('2027-05');
    await form.locator('[name=contribution]').fill('10');
    await form.locator('[name=inflation]').fill('0');
    for (const [nominal, expected] of [['-1e-100', '2027-06'], ['0', '2027-05'], ['1e-100', '2027-05']]) {
        await form.locator('[name=nominal]').fill(nominal);
        await form.locator('button[type=submit]').click();
        assert.equal(await reached.innerText(), expected, nominal);
    }

    await editFire(page, 101);
    await form.locator('[name=target]').fill('2035-07');
    await form.locator('[name=contribution]').fill('0.01');
    await form.locator('[name=inflation]').fill('0');
    const oneKopeck = currency.format(0.01).replace(/\s/gu, '');
    for (const [nominal, expected] of [['0', oneKopeck], ['1e-30', '<' + oneKopeck]]) {
        await form.locator('[name=nominal]').fill(nominal);
        await form.locator('button[type=submit]').click();
        assert.equal((await form.locator('[data-required]').textContent()).replace(/\s/gu, ''), expected, nominal);
    }

    await page.goto(investments);
    const account = page.locator('.investment-account').filter({ hasText: 'Projection balance' });
    await account.locator('[name="closingValue"]').fill('0');
    await account.locator('button[type="submit"]').click();
    await account.getByRole('status').waitFor();
    await editFire(page, 220);
    assert.equal(await amount(page.locator('#fire-capital')), 0);
    await form.locator('[name=target]').fill('2027-05');
    await form.locator('[name=contribution]').fill('1.01');
    await form.locator('[name=inflation]').fill('0');
    for (const [nominal, expected] of [
        ['12874.633789062499999999999999999999', '2,52₽'],
        ['12874.6337890625', '2,53₽'],
    ]) {
        await form.locator('[name=nominal]').fill(nominal);
        await submitScenario.click();
        assert.equal((await form.locator('[data-projected]').textContent()).replace(/\s/gu, ''), expected);
    }

    await editFire(page, 10);
    await form.locator('[name=target]').fill('2027-05');
    await form.locator('[name=contribution]').fill('3.03');
    await form.locator('[name=nominal]').fill('0');
    await form.locator('[name=inflation]').fill('217678233500');
    await submitScenario.click();
    assert.equal((await form.locator('[data-projected]').textContent()).replace(/\s/gu, ''), '3,54₽');

    await form.locator('[name=target]').fill('9999-12');
    await form.locator('[name=contribution]').fill('0');
    await form.locator('[name=nominal]').fill('10');
    await form.locator('[name=inflation]').fill('0');
    await form.locator('button[type=submit]').click();
    assert.equal(await form.locator('[data-results]').isVisible(), true);
    assert.equal((await form.locator('[data-projected]').textContent()).replace(/\s/gu, ''),
            currency.format(0).replace(/\s/gu, ''));
    assert.equal((await form.locator('[data-required]').textContent()).replace(/\s/gu, ''),
            '<' + currency.format(0.01).replace(/\s/gu, ''));
    assert.equal(await reached.innerText(), 'Цель недостижима при этих условиях');

    await form.evaluate(element => {
        element.dataset.capital = '9007199254740993';
        element.dataset.goal = '9007199254740994';
    });
    await form.locator('[name=target]').fill('2027-04');
    await form.locator('[name=nominal]').fill('0');
    await submitScenario.click();
    await assertScenarioAmounts(9007199254740993n, 1);
    assert.equal(await reached.innerText(), 'Цель недостижима при этих условиях');

    await form.evaluate(element => {
        element.dataset.capital = '3.03';
        element.dataset.goal = '1';
    });
    await form.locator('[name=target]').fill('2028-03');
    await form.locator('[name=inflation]').fill('500');
    await submitScenario.click();
    assert.equal((await form.locator('[data-projected]').textContent()).replace(/\s/gu, ''), '0,51₽');

    const goalForm = page.locator('#capital-goal-form');
    await goalForm.locator('[name=amount]').fill('9007199254740993');
    await Promise.all([page.waitForNavigation(), goalForm.locator('button[type=submit]').click()]);
    assert.equal(await amount(page.locator('#fire-capital')), 0);
    assert.equal(await form.getAttribute('data-goal'), '9007199254740993');
    await form.locator('[name=target]').fill('2027-04');
    await form.locator('[name=contribution]').fill('0');
    await form.locator('[name=nominal]').fill('0');
    await form.locator('[name=inflation]').fill('0');
    await submitScenario.click();
    await assertScenarioAmounts(0, 9007199254740993n);
    assert.equal(await reached.innerText(), 'Цель недостижима при этих условиях');

    // Saved goals use whole rubles. Exercise a fractional goal in the calculation form.
    await form.evaluate(element => { element.dataset.goal = '9007199254740993.01'; });
    await submitScenario.click();
    assert.equal((await form.locator('[data-required]').textContent()).replace(/\s/gu, ''),
            '9007199254740993,01₽');
});
