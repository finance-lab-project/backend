const test = require('node:test');
const assert = require('node:assert/strict');
const { projectFire } = require('../../main/resources/static/fire-projection.js');
const Decimal = require('../../main/resources/static/vendor/decimal-light-2.5.1.min.js');
const input = { start: '2026-11', target: '2027-11', capital: 100, goal: 220, contribution: 10, nominal: 0, inflation: 0 };

test('real end-month flows and a calendar goal date', () => {
    const expected = { projected: '220', required: '10', requiredBelowKopeck: false, reached: '2027-11', beyondCalendar: false };
    assert.deepEqual(projectFire(input), expected);
    assert.deepEqual(projectFire({ ...input, nominal: 8, inflation: 8 }), expected);
});

test('positive real growth compounds end-of-month contributions', () => {
    const { projected, required, reached } = projectFire({ ...input, nominal: 21, inflation: 10 });
    assert.ok(Math.abs(projected - 235.405366) < 1e-6, `Projected capital: ${projected}`);
    assert.ok(Math.abs(required - 8.771554) < 1e-6, `Required monthly contribution: ${required}`);
    assert.equal(reached, '2027-10');
});

test('an exact annual growth boundary reaches the goal in the twelfth month', () => {
    assert.deepEqual(projectFire({ ...input, goal: 150, nominal: 50, contribution: 0 }), {
        projected: '150', required: '0', requiredBelowKopeck: false, reached: '2027-11', beyondCalendar: false
    });
});

test('distinguishes exact one-month growth from a return just below the threshold', () => {
    const scenario = { ...input, start: '2027-03', target: '2027-04', goal: 150, contribution: 0 };
    const exact = projectFire({ ...scenario, nominal: '12874.6337890625' });
    assert.equal(exact.required, '0');
    assert.equal(exact.reached, '2027-04');
    const below = projectFire({ ...scenario, nominal: '12874.6337890624' + '9'.repeat(63) });
    assert.ok(below.required > 0 && below.required < 0.01);
    assert.equal(below.reached, '2027-05');
});

test('end-of-month contributions reach an exact whole-year goal in the twelfth month', () => {
    const scenario = { ...input, capital: 0, goal: 527345, contribution: 2048, nominal: 12874.6337890625 };
    const { projected, ...result } = projectFire(scenario);
    assert.ok(Math.abs(Number(projected) - 527345) < 1e-9);
    assert.ok(new Decimal(result.required).minus(2048).abs().lt('1e-60'));
    assert.equal(result.requiredBelowKopeck, false);
    assert.equal(result.reached, '2027-11');
    assert.equal(result.beyondCalendar, false);
    assert.equal(projectFire({ ...scenario, goal: 527345.01 }).reached, '2027-12');
});

test('distinguishes an exact growth-only target from a genuine sub-kopeck monthly contribution', () => {
    const scenario = { ...input, goal: 113, nominal: 13, contribution: 0 };
    const exact = projectFire(scenario);
    assert.equal(exact.required, '0');
    assert.equal(exact.reached, '2027-11');
    assert.ok(Math.abs(exact.projected - 113) < 1e-12);
    const nearby = projectFire({ ...scenario, goal: 113.01 });
    assert.ok(nearby.required > 0 && nearby.required < 0.01);
});

test('a nominal return just above minus 100 percent retains positive monthly growth factor', () => {
    const { projected, required } = projectFire({
        ...input, target: '2026-12', nominal: -99.99999999999999, inflation: 100
    });
    assert.ok(Number(projected) > 10, `Projected capital: ${projected}`);
    assert.ok(required < 220, `Required monthly contribution: ${required}`);
});

test('missing inputs, already reached and unreachable goals', () => {
    assert.equal(projectFire({ ...input, nominal: NaN }), null);
    assert.equal(projectFire({ ...input, target: input.start }), null);
    assert.equal(projectFire({ ...input, goal: 90 }).reached, input.start);
    assert.equal(projectFire({ ...input, contribution: 0 }).reached, null);
    assert.equal(projectFire({ ...input, inflation: 90, contribution: 1 }).reached, null);
});

test('a distant target with no starting capital or contributions remains unreachable', () => {
    const { projected, required, reached, beyondCalendar } = projectFire({
        ...input, start: '2027-03', target: '9999-12', capital: 0, contribution: 0, nominal: 10
    });
    assert.equal(projected, '0');
    assert.ok(new Decimal(required).isPositive());
    assert.equal(reached, null);
    assert.equal(beyondCalendar, false);
});

test('a declining portfolio can approach its equilibrium without reaching it', () => {
    const scenario = { ...input, start: '2027-03', target: '2028-03', goal: 363, nominal: -28.48173597357932 };
    for (const goal of [363, 364]) {
        const projection = projectFire({ ...scenario, goal });
        assert.equal(projection.reached, null);
        assert.equal(projection.beyondCalendar, false);
    }
    assert.equal(projectFire({ ...scenario, goal: 362 }).reached, '2043-11');
});

test('a positive gain just above equilibrium reaches the goal in December 2326', () => {
    const scenario = { ...input, start: '2027-03', target: '2028-03', goal: 1000, nominal: -11.36151282838707 };
    const result = projectFire(scenario);
    assert.equal(result.reached, '2326-12');
    assert.equal(result.beyondCalendar, false);
});

test('a return just below 50 percent misses the March goal and requires a positive contribution', () => {
    const scenario = { ...input, start: '2027-03', target: '2028-03', goal: 150, contribution: 0 };
    const exact = projectFire({ ...scenario, nominal: 50 });
    assert.equal(exact.required, '0');
    assert.equal(exact.reached, '2028-03');
    for (const nominal of [49.99999999999999, '49.9999999999999999', '49.' + '9'.repeat(68)]) {
        const below = projectFire({ ...scenario, nominal });
        assert.ok(below.required > 0 && below.required < 0.01);
        assert.equal(below.reached, '2028-04');
    }
});

test('distinguishes exact two-month growth from a return just below the threshold', () => {
    const scenario = { ...input, start: '2027-03', target: '2027-05', goal: 225, contribution: 0 };
    const exact = projectFire({ ...scenario, nominal: '12874.6337890625' });
    assert.equal(exact.required, '0');
    assert.equal(exact.reached, '2027-05');
    const below = projectFire({ ...scenario, nominal: '12874.6337890624' + '9'.repeat(63) });
    assert.deepEqual([below.required > 0 && below.required < 0.01, below.reached], [true, '2027-06']);
});

test('an April balance just below the goal with a contribution first reaches it in May', () => {
    const scenario = { ...input, start: '2027-03', target: '2027-04', goal: 160 };
    assert.equal(projectFire({ ...scenario, nominal: '12874.6337890625' }).reached, '2027-04');
    assert.equal(projectFire({ ...scenario, nominal: '12874.6337890624' + '9'.repeat(63) }).reached, '2027-05');
});

test('an out-of-range decimal exponent is invalid', () => {
    assert.equal(projectFire({ ...input, nominal: '1e-9999999999999999' }), null);
});

test('monthly contributions distinguish exact and adjacent multi-month goal dates', () => {
    const start = '2027-03';
    const exact = '12874.6337890625'; // Exactly 50% growth per month.
    for (const digits of [63, 110]) {
        const below = '12874.6337890624' + '9'.repeat(digits);
        const above = exact + '0'.repeat(digits - 1) + '1';
        for (const [target, goal, next] of [['2027-05', 250, '2027-06'], ['2027-06', 385, '2027-07']]) {
            const scenario = { ...input, start, target, goal };
            assert.equal(projectFire({ ...scenario, nominal: exact }).reached, target);
            assert.equal(projectFire({ ...scenario, nominal: below }).reached, next);
            assert.equal(projectFire({ ...scenario, nominal: above }).reached, target);
        }
    }
});

test('near-zero returns distinguish the first month reaching a contribution-funded goal', () => {
    const scenario = { ...input, start: '2027-03', target: '2027-05', goal: 120 };
    for (const [nominal, reached] of [['-1e-100', '2027-06'], ['0', '2027-05'], ['1e-100', '2027-05']]) {
        assert.equal(projectFire({ ...scenario, nominal }).reached, reached, nominal);
    }
});

test('rates below the supported magnitude are rejected before comparing balances', () => {
    const scenario = { ...input, start: '2027-03', target: '2027-05', goal: 120 };
    assert.equal(projectFire({ ...scenario, nominal: '-1e-324' }).reached, '2027-06');
    assert.equal(projectFire({ ...scenario, nominal: '-1e-400' }), null);
    assert.equal(projectFire({ ...scenario, inflation: '1e-400' }), null);
});

function submitProjection(dataset, values) {
    const { readFileSync } = require('node:fs');
    const { runInNewContext } = require('node:vm');
    const script = readFileSync(require.resolve('../../main/resources/static/fire-projection.js'), 'utf8');
    const outputs = Object.fromEntries(['results', 'error', 'projected', 'required', 'reached']
            .map(name => [`[data-${name}]`, {}]));
    let submit;
    const form = {
        dataset,
        elements: Object.fromEntries(Object.entries(values)
                .map(([name, value]) => [name, { value }])),
        querySelector: selector => outputs[selector],
        addEventListener: (type, listener) => { if (type === 'submit') submit = listener; }
    };
    runInNewContext(script, {
        Decimal: require('../../main/resources/static/vendor/decimal-light-2.5.1.min.js'),
        document: { documentElement: { lang: 'ru' }, querySelectorAll: () => [form] }
    });
    submit({ preventDefault() {} });
    return outputs;
}

test('rounds an exact half-kopeck projection up in the localized result', () => {
    for (const [nominal, expected] of [
        ['12874.633789062499999999999999999999', '2,52₽'],
        ['12874.6337890625', '2,53₽'],
    ]) {
        const outputs = submitProjection({ capital: '0', goal: '220', start: '2027-03' },
                { target: '2027-05', contribution: '1.01', nominal, inflation: '0' });
        assert.equal(outputs['[data-projected]'].textContent.replace(/\s/gu, ''), expected, nominal);
    }
});

test('rounds a whole-year half-kopeck balance with a recurring annual factor up', () => {
    const outputs = submitProjection({ capital: '3.03', goal: '1', start: '2027-03' },
            { target: '2028-03', contribution: '0', nominal: '0', inflation: '500' });
    assert.equal(outputs['[data-projected]'].textContent.replace(/\s/gu, ''), '0,51₽');
});

test('rounds a half-kopeck projection with a recurring monthly factor up', () => {
    for (const [inflation, expected] of [
        ['217678233500', '3,54₽'],
        ['217678233500.' + '0'.repeat(68) + '1', '3,53₽'],
    ]) {
        const outputs = submitProjection({ capital: '0', goal: '10', start: '2027-03' },
                { target: '2027-05', contribution: '3.03', nominal: '0', inflation });
        assert.equal(outputs['[data-projected]'].textContent.replace(/\s/gu, ''), expected, inflation);
    }
});

test('displays a projected balance above the safe integer limit without losing a ruble', () => {
    const outputs = submitProjection({
        capital: '9007199254740993', goal: '9007199254740994', start: '2027-03',
        unreachable: 'Цель недостижима при этих условиях'
    }, { target: '2027-04', contribution: '0', nominal: '0', inflation: '0' });
    assert.equal(outputs['[data-projected]'].textContent.replace(/\s/gu, ''), '9007199254740993,00₽');
    assert.equal(outputs['[data-required]'].textContent.replace(/\s/gu, ''), '1,00₽');
    assert.equal(outputs['[data-reached]'].textContent, 'Цель недостижима при этих условиях');
});

test('distinguishes a required contribution just below one kopeck from exactly one kopeck', () => {
    const dataset = { capital: '100', goal: '101', start: '2027-03' };
    for (const [nominal, expected] of [['0', '0,01₽'], ['1e-30', '<0,01₽']]) {
        const outputs = submitProjection(dataset, { target: '2035-07', contribution: '0.01', nominal, inflation: '0' });
        assert.equal(outputs['[data-required]'].textContent.replace(/\s/gu, ''), expected, nominal);
    }
});

test('displays the exact required one-month contribution above the safe integer limit', () => {
    for (const [goal, expected] of [['9007199254740993', '9007199254740993,00₽'],
            ['9007199254740993.01', '9007199254740993,01₽']]) {
        const outputs = submitProjection({ capital: '0', goal, start: '2027-03' },
                { target: '2027-04', contribution: '0', nominal: '0', inflation: '0' });
        assert.equal(outputs['[data-required]'].textContent.replace(/\s/gu, ''), expected);
    }
});
