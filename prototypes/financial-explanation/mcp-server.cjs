const { createInterface } = require('node:readline');
const { readOpeningBalance, fixtureReadCount } = require('./fixture.cjs');

const protocolVersion = '2025-06-18';
const tool = {
    name: 'read_opening_balance',
    description: 'Read figures from the synthetic Issue #79 opening-balance example.',
    annotations: { readOnlyHint: true },
    inputSchema: {
        type: 'object',
        properties: { scenario: { type: 'string', enum: ['complete', 'missing-observation'] } },
        required: ['scenario'],
        additionalProperties: false
    }
};

function reply(message) {
    if (!message || message.jsonrpc !== '2.0' || typeof message.method !== 'string') {
        return { error: { code: -32600, message: 'Invalid request' } };
    }
    if (!Object.hasOwn(message, 'id')) return;
    switch (message.method) {
        case 'initialize':
            return { result: {
                protocolVersion,
                capabilities: { tools: {} },
                serverInfo: { name: 'finance-lab-synthetic-explanation', version: '0.1.0' }
            } };
        case 'ping':
            return { result: {} };
        case 'tools/list':
            return { result: { tools: [tool] } };
        case 'tools/call': {
            const args = message.params?.arguments;
            if (message.params?.name !== tool.name || !args ||
                typeof args !== 'object' || Object.keys(args).length !== 1 ||
                !tool.inputSchema.properties.scenario.enum.includes(args.scenario)) {
                return { error: { code: -32602, message: 'Expected the synthetic read tool and a scenario' } };
            }
            const figures = readOpeningBalance(args);
            return { result: {
                content: [{ type: 'text', text: JSON.stringify(figures) }],
                structuredContent: figures,
                _meta: { 'finance-lab/fixtureReads': fixtureReadCount() }
            } };
        }
        default:
            return { error: { code: -32601, message: 'Method not found' } };
    }
}

createInterface({ input: process.stdin, crlfDelay: Infinity }).on('line', line => {
    let message;
    let response;
    try {
        message = JSON.parse(line);
        response = reply(message);
    } catch (error) {
        if (!(error instanceof SyntaxError)) throw error;
        response = { error: { code: -32700, message: 'Parse error' } };
    }
    if (response) {
        process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: message?.id ?? null, ...response }) + '\n');
    }
});
