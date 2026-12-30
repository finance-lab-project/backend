const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');
const resources = path.resolve(__dirname, '../../main/resources');
const read = file => readFileSync(path.join(resources, file), 'utf8');

function marketMessages(lang) {
    const bundle = Object.fromEntries(read('messages' + (lang === 'en' ? '_en' : '') + '.properties')
        .split('\n').filter(line => line.includes('=')).map(line => {
            const index = line.indexOf('=');
            return [line.slice(0, index), line.slice(index + 1)];
        }));
    const tag = read('templates/investment-ledger.html').match(/<script\b[^>]*market-valuations\.js[^>]*>/)[0];
    return Object.fromEntries([...tag.matchAll(/data-([a-z-]+)=#\{([\w.-]+)\}/g)]
        .map(([, attr, key]) => [attr.replace(/-([a-z])/g, (_, letter) => letter.toUpperCase()), bundle[key]]));
}

for (const lang of ['ru','en']) {
    test('stored manual quote success, dated source and latest failure render in ' + lang, () => {
        const controls = new Map();
        function control(name) {
            if (!controls.has(name)) controls.set(name, {
                addEventListener() {},
                querySelector: control,
                replaceChildren(...children) { this.children = children; this.childElementCount = children.length; },
            });
            return controls.get(name);
        }
        const time = '2026-11-30T09:12:34Z';
        const position = {instrument: 'TEST-RU', units: '2', source: 'Синтетические данные (формат MOEX)',
            board: 'DEMO-B', currency: 'RUB', quoteUnit: '% от номинала', price: '95.25', tradeDate: '2026-11-27',
            nominal: '1000', accrued: '10', cleanValue: '1905', value: '1925', ageDays: 3};
        const panel = control('#market-valuations');
        panel.isConnected = true;
        panel.closest = control;
        panel.dataset = {url: '/ledger/valuations', quotes: JSON.stringify([position]), succeededAt: time, failed: 'true'};
        control('[data-interval]').value = '0';
        const currentScript = new EventTarget();
        currentScript.dataset = marketMessages(lang);
        const document = {documentElement: {lang}, currentScript, querySelector: control,
            createElement: () => ({})};
        vm.runInNewContext(read('static/market-valuations.js'), {document, Intl, Date, clearTimeout() {}});
        const details = control('[data-positions]').children[0].textContent;
        assert.ok(details.includes('TEST-RU') && details.includes('DEMO-B') && details.includes('1925 RUB'));
        const source = lang === 'en' ? 'Synthetic data (MOEX format)' : 'Синтетические данные (формат MOEX)';
        const date = lang === 'en' ? 'Trade date: November 27, 2026' : 'Дата торгов: 2026-11-27';
        assert.ok(details.includes(lang === 'en' ? '95.25 % of face value' : '95.25 % от номинала'));
        assert.ok(details.includes(date));
        assert.equal(control('[data-successful-source]').textContent, source + ' · ' + date);
        assert.equal(control('time').dateTime, time);
        assert.ok(control('time').textContent.endsWith(lang === 'en' ? '(MSK)' : '(МСК)'));
        assert.equal(control('[role="status"]').textContent, lang === 'en'
            ? 'Could not refresh quotes. Showing the last available data.'
            : 'Не удалось обновить котировки. Показаны последние полученные данные.');
    });
}
