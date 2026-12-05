const { spawn } = require('node:child_process');
const { join } = require('node:path');
const { createInterface } = require('node:readline');
const { readOpeningBalance, fixtureReadCount } = require('./fixture.cjs');

async function withMcpSession(run) {
    const server = spawn(process.execPath, [join(__dirname, 'mcp-server.cjs')], {
        env: {},
        stdio: ['pipe', 'pipe', 'inherit']
    });
    const lines = createInterface({ input: server.stdout })[Symbol.asyncIterator]();
    const timeout = setTimeout(() => server.kill(), 5000);
    let id = 0;
    let toolCalls = 0;
    const notify = message => server.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...message }) + '\n');
    async function request(method, params) {
        if (method === 'tools/call') toolCalls++;
        notify({ id: ++id, method, params });
        const { value, done } = await lines.next();
        if (done) throw new Error('MCP server closed before responding');
        const response = JSON.parse(value);
        if (response.jsonrpc !== '2.0' || response.id !== id || !response.result) {
            throw new Error(response.error?.message ?? 'Unexpected MCP response');
        }
        return response.result;
    }

    try {
        const session = await request('initialize', {
            protocolVersion: '2025-06-18',
            capabilities: {},
            clientInfo: { name: 'finance-lab-offline-comparison', version: '0.1.0' }
        });
        if (session.protocolVersion !== '2025-06-18' || !session.capabilities.tools) {
            throw new Error('MCP tool support unavailable');
        }
        notify({ method: 'notifications/initialized' });
        const result = await run(request);
        return { result, toolCalls };
    } finally {
        clearTimeout(timeout);
        server.stdin.end();
        await lines.return();
    }
}

async function measureMcpRead(scenario) {
    const { result, toolCalls } = await withMcpSession(async request => {
        const { tools } = await request('tools/list');
        const tool = tools.find(({ name }) => name === 'read_opening_balance');
        if (!tool) throw new Error('Synthetic read tool unavailable');
        return request('tools/call', { name: tool.name, arguments: { scenario } });
    });
    if (result.isError || !result.structuredContent) throw new Error('Synthetic read failed');
    return {
        figures: result.structuredContent,
        reads: result._meta?.['finance-lab/fixtureReads'],
        toolCalls
    };
}

async function readViaMcp(scenario) {
    return (await measureMcpRead(scenario)).figures;
}

function explain(figures) {
    const { fixture, currency, recordedNetMovement, observedBalance, subsequentExpense } = figures;
    const money = amount => new Intl.NumberFormat('en-US').format(amount) + ' ' + currency;
    const sources = `[${fixture}] Recorded net movement: ${money(recordedNetMovement)}. `
        + `Observed balance: ${observedBalance === null ? 'unavailable' : money(observedBalance)}. `
        + `Subsequent expense: ${money(subsequentExpense)}.`;
    const openingBalance = observedBalance === null ? null : observedBalance - recordedNetMovement;
    const balanceAfterExpense = observedBalance === null ? null : observedBalance - subsequentExpense;
    const calculation = observedBalance === null
        ? 'The observed balance is missing. The opening balance and balance after the expense are unknown.'
        : `Opening balance = observed balance minus net movement = ${money(observedBalance)} `
            + `− (${money(recordedNetMovement)}) = ${money(openingBalance)}. `
            + `After the expense, ${money(observedBalance)} − ${money(subsequentExpense)} `
            + `= ${money(balanceAfterExpense)}.`;
    return { openingBalance, balanceAfterExpense, text: sources + ' ' + calculation };
}

async function compare(scenario) {
    const before = fixtureReadCount();
    const direct = readOpeningBalance({ scenario });
    const directReads = fixtureReadCount() - before;
    const mcp = await measureMcpRead(scenario);
    return {
        scenario,
        measurement: 'offline',
        direct: { figures: direct, explanation: explain(direct), reads: directReads, toolCalls: 0, modelCalls: 0 },
        mcp: { ...mcp, explanation: explain(mcp.figures), modelCalls: 0 },
        modelUsage: 'unavailable',
        subscriptionPricePerCall: 'unavailable'
    };
}

if (require.main === module) {
    compare(process.argv[2]).then(
        report => console.log(JSON.stringify(report, null, 2)),
        error => {
            console.error(error.message);
            process.exitCode = 1;
        }
    );
}

module.exports = { compare, readViaMcp, withMcpSession };
