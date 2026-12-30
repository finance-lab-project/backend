const BaseDecimal = (typeof module === 'undefined' ? globalThis.Decimal
        : require('./vendor/decimal-light-2.5.1.min.js')).clone({ precision: 80 });

function monthIndex(month) {
    const matched = /^(\d{4})-(0[1-9]|1[0-2])$/.exec(month);
    return matched ? Number(matched[1]) * 12 + Number(matched[2]) - 1 : NaN;
}

// For n end-of-period payments, return factor^n and 1 + factor + ... + factor^(n-1).
// Doubling the period also works at zero growth and avoids subtracting nearly equal powers.
function annuityTerms(factor, periods) {
    const Decimal = factor.constructor;
    const one = new Decimal(1);
    if (periods === 0 || factor.eq(one)) return { growth: one, payments: new Decimal(periods) };
    const half = annuityTerms(factor, Math.floor(periods / 2));
    const growth = half.growth.times(half.growth);
    const payments = half.payments.times(one.plus(half.growth));
    return periods % 2 ? { growth: growth.times(factor), payments: payments.plus(growth) } : { growth, payments };
}

function projectFire(inputs) {
    try {
        return calculateProjection(inputs);
    } catch (error) {
        if (error.message.startsWith('[DecimalError] Exponent out of range:')) return null;
        throw error;
    }
}

function calculateProjection({ capital, goal, start, target, contribution, nominal, inflation }) {
    const first = monthIndex(start);
    const months = monthIndex(target) - first;
    const validAmount = v => (typeof v === 'number' || (typeof v === 'string'
            && /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:e[+-]?\d+)?$/i.test(v))) && Number.isFinite(Number(v));
    if (!(months > 0) || ![capital, goal, contribution, nominal, inflation].every(validAmount)) return null;
    // Keep the significant digits supplied on the form, plus guard digits for compounding
    // and comparison across the supported calendar. Each scenario has its own context.
    const significantDigits = Math.max(...[capital, goal, contribution, nominal, inflation]
            .map(value => new BaseDecimal(value).precision()));
    // Adding a small percentage to 100 also needs room for its leading fractional zeros.
    // Reject rates that require more exponent-based padding than the calculator supports.
    const ratePadding = Math.max(...[nominal, inflation].map(value => {
        const decimal = new BaseDecimal(value);
        return Math.max(0, decimal.decimalPlaces() - decimal.precision() + 1);
    }));
    if (ratePadding > 324) return null;
    const precision = Math.max(80, significantDigits + ratePadding + 32);
    const FireDecimal = BaseDecimal.clone({ precision });
    const arithmeticTolerance = new FireDecimal('1e-' + (precision - 10));
    const principal = new FireDecimal(capital);
    const targetCapital = new FireDecimal(goal);
    const flow = new FireDecimal(contribution);
    if (!targetCapital.isPositive() || flow.isNegative()
            || new FireDecimal(nominal).lte(-100) || new FireDecimal(inflation).lte(-100)) return null;
    const inflationBase = new FireDecimal(100).plus(inflation);
    const nominalBase = new FireDecimal(100).plus(nominal);
    const annualFactor = nominalBase.div(inflationBase);
    // Start with a fixed-precision twelfth root, then refine it in the scenario context.
    // Integer powers in Newton's iteration do not depend on a fixed logarithm constant.
    const seed = new BaseDecimal(annualFactor.toString()).pow(new BaseDecimal(1).div(12));
    let monthlyFactor = new FireDecimal(seed.toString());
    for (let digits = 64; digits < precision * 2; digits *= 2) {
        monthlyFactor = monthlyFactor.times(11).plus(annualFactor.div(monthlyFactor.pow(11))).div(12);
    }
    // Recover a terminating root exactly so its residual cannot move a balance below
    // a currency rounding midpoint. Verify against the annual ratio before using it.
    const candidate = monthlyFactor.toSignificantDigits(precision - 16, FireDecimal.ROUND_HALF_UP);
    const RootDecimal = FireDecimal.clone({
        precision: Math.max(precision, 12 * candidate.precision() + inflationBase.precision())
    });
    const exactRoot = new RootDecimal(candidate.toString()).pow(12)
            .times(inflationBase.toString()).eq(nominalBase.toString());
    if (exactRoot) monthlyFactor = candidate;
    const year = annuityTerms(monthlyFactor, 12);
    // (factor^12 - 1) / (1 + factor + ... + factor^11) retains very small monthly rates.
    const rate = exactRoot ? monthlyFactor.minus(1)
            : new FireDecimal(nominal).minus(inflation).div(inflationBase).div(year.payments);

    // Non-terminating division rounds at the working precision.
    // Remove only residuals at that arithmetic precision, before dividing by the annuity.
    function gap(a, b) {
        const difference = a.minus(b);
        const scale = a.abs().plus(b.abs());
        return difference.abs().lte(scale.times(arithmeticTolerance)) ? new FireDecimal(0) : difference;
    }

    function terms(n) {
        const years = annuityTerms(exactRoot ? year.growth : annualFactor, Math.floor(n / 12));
        const tail = annuityTerms(monthlyFactor, n % 12);
        return { growth: years.growth.times(tail.growth),
            payments: year.payments.times(years.payments).times(tail.growth).plus(tail.payments) };
    }

    const initialGain = gap(flow, principal.times(rate).neg());
    function balance(t) {
        return principal.isNegative() ? principal.plus(initialGain.times(t.payments))
                : principal.times(t.growth).plus(flow.times(t.payments));
    }

    function growthShortfall(n, growth) {
        if (n % 12 !== 0) {
            const shortfall = gap(targetCapital, principal.times(growth));
            if (!shortfall.isZero() || !principal.isPositive()) return shortfall;
            // Reduce n/12 and raise both balances to its denominator to avoid rounding the root.
            let divisor = 12;
            let remainder = n % divisor;
            while (remainder !== 0) {
                [divisor, remainder] = [remainder, divisor % remainder];
            }
            const power = 12 / divisor;
            const periods = n / divisor;
            const inflationPower = inflationBase.pow(periods);
            const scaledDifference = targetCapital.pow(power).times(inflationPower)
                    .minus(principal.pow(power).times(nominalBase.pow(periods)));
            // Factor the difference of powers to recover the shortfall in RUB.
            const ratio = principal.times(growth).div(targetCapital);
            return scaledDifference.div(inflationPower.times(targetCapital.pow(power - 1))
                    .times(annuityTerms(ratio, power).payments));
        }
        // Subtract before dividing to preserve equality and small shortfalls for whole years.
        const years = n / 12;
        const divisor = inflationBase.pow(years);
        return targetCapital.times(divisor).minus(principal.times(nominalBase.pow(years))).div(divisor);
    }

    const horizon = terms(months);
    // In a whole-year projection without payments, multiply the principal before
    // dividing so a recurring annual ratio cannot truncate an exact currency midpoint.
    const projectedBalance = flow.isZero() && months % 12 === 0
            ? principal.times(nominalBase.pow(months / 12)).div(inflationBase.pow(months / 12))
            : balance(horizon);
    // Restore half-kopeck ties within the arithmetic error of a recurring factor
    // before currency formatting. Keep goal comparisons on the original balances.
    const midpoint = projectedBalance.toDecimalPlaces(3, FireDecimal.ROUND_HALF_UP);
    const wholeKopecks = midpoint.toDecimalPlaces(2, FireDecimal.ROUND_DOWN);
    const projected = (midpoint.minus(wholeKopecks).abs().eq('0.005') && gap(projectedBalance, midpoint).isZero()
            ? midpoint : projectedBalance).toString();
    const shortfall = growthShortfall(months, horizon.growth);
    const requiredAmount = shortfall.isPositive() ? shortfall.div(horizon.payments) : new FireDecimal(0);
    const requiredBelowKopeck = requiredAmount.isPositive() && requiredAmount.lt('0.01');
    const required = requiredAmount.toString();
    if (!Number.isFinite(Number(projected)) || !Number.isFinite(Number(required))) return null;

    let reached = null;
    let beyondCalendar = false;
    if (principal.gte(targetCapital)) {
        reached = start;
    } else if (initialGain.isPositive() && (!rate.isNegative() || gap(flow, targetCapital.times(rate).neg()).isPositive())) {
        // Constant end-month flow makes the trajectory monotone. Search whole months directly.
        const last = monthIndex('9999-12') - first;
        const meetsGoal = n => {
            if (n === 1 && principal.isPositive()) {
                // Remove the end-of-month payment, then compare without rounding the twelfth root.
                const threshold = targetCapital.minus(flow);
                return !threshold.isPositive()
                        || principal.pow(12).times(nominalBase).gte(threshold.pow(12).times(inflationBase));
            }
            const t = terms(n);
            if (flow.isZero() && principal.isPositive()) {
                return growthShortfall(n, t.growth).lte(0);
            }
            // Compare payments with the shortfall so rounding tolerance scales with the flow.
            return n % 12 !== 0 || principal.isNegative() ? gap(balance(t), targetCapital).gte(0)
                    : gap(flow.times(t.payments), growthShortfall(n, t.growth)).gte(0);
        };
        let low = 0;
        let high = Math.min(1, last);
        while (high < last && !meetsGoal(high)) {
            low = high;
            high = Math.min(high * 2, last);
        }
        if (meetsGoal(high)) {
            while (low + 1 < high) {
                const middle = Math.floor((low + high) / 2);
                if (meetsGoal(middle)) high = middle;
                else low = middle;
            }
            const index = first + high;
            reached = String(Math.floor(index / 12)).padStart(4, '0') + '-' + String(index % 12 + 1).padStart(2, '0');
        } else {
            beyondCalendar = true;
        }
    }
    return { projected, required, requiredBelowKopeck, reached, beyondCalendar };
}

function bindProjection(form) {
    const data = form.dataset;
    const formatter = new Intl.NumberFormat(document.documentElement.lang, {
        style: 'currency', currency: 'RUB', maximumFractionDigits: 2
    });
    const results = form.querySelector('[data-results]');
    const error = form.querySelector('[data-error]');
    form.addEventListener('input', () => { results.hidden = true; error.hidden = true; });
    form.addEventListener('submit', event => {
        event.preventDefault();
        const fields = form.elements;
        const scenario = projectFire({ capital: data.capital, goal: data.goal, start: data.start,
            target: fields.target.value, contribution: fields.contribution.value,
            nominal: fields.nominal.value, inflation: fields.inflation.value });
        error.hidden = scenario !== null;
        results.hidden = scenario === null;
        if (scenario === null) return;
        // Intl formats the decimal string without narrowing it to a Number.
        form.querySelector('[data-projected]').textContent = formatter.format(scenario.projected);
        form.querySelector('[data-required]').textContent = scenario.requiredBelowKopeck
                ? '< ' + formatter.format(0.01) : formatter.format(scenario.required);
        form.querySelector('[data-reached]').textContent = scenario.reached
                ?? (scenario.beyondCalendar ? data.beyond : data.unreachable);
    });
    form.hidden = false;
}

if (typeof document !== 'undefined') {
    const mount = () => document.querySelectorAll('[data-fire-scenario]').forEach(bindProjection);
    document.currentScript?.addEventListener('finance:mount', mount);
    mount();
}
if (typeof module !== 'undefined') module.exports = { projectFire };
