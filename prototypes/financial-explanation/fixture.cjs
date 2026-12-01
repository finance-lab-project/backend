let reads = 0;

function readOpeningBalance({ scenario }) {
    if (scenario !== 'complete' && scenario !== 'missing-observation') {
        throw new RangeError('Unknown synthetic scenario');
    }
    reads++;
    return {
        fixture: 'Issue #79 synthetic opening-balance example',
        currency: 'RUB',
        recordedNetMovement: -50000,
        observedBalance: scenario === 'complete' ? 100000 : null,
        subsequentExpense: 5000
    };
}

module.exports = { readOpeningBalance, fixtureReadCount: () => reads };
