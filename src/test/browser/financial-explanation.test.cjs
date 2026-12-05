const assert = require('node:assert/strict');
const { execFileSync, spawnSync } = require('node:child_process');
const { mkdtempSync, rmSync, writeFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { delimiter, dirname, join, resolve } = require('node:path');
const { test } = require('node:test');
const { compare, readViaMcp, withMcpSession } = require('../../../prototypes/financial-explanation/compare.cjs');
const verifier = resolve(__dirname, '../../../prototypes/financial-explanation/verify-live.py');

test('live verifier shows help with no account environment', () => {
    const help = execFileSync('python3', [verifier, '--help'], {
        encoding: 'utf8',
        env: { PATH: process.env.PATH },
        timeout: 5000
    });
    assert.match(help, /--scenario \{complete,missing-observation\}/);
    assert.match(help, /--path \{direct,mcp\}/);
});

function stubCodex() {
    const assert = require('node:assert/strict');
    const { readFileSync, writeFileSync } = require('node:fs');
    const args = process.argv.slice(2);
    const config = args.flatMap((arg, index) => arg === '-c' ? [args[index + 1]] : []);
    assert.deepEqual(config.filter(value => value.startsWith('forced_login_method=')),
        ['forced_login_method="chatgpt"']);
    assert.deepEqual(config.filter(value => value.startsWith('model_provider=')),
        ['model_provider="openai"']);
    assert.ok(args.includes('--ignore-user-config'));
    assert.equal(args[args.indexOf('--sandbox') + 1], 'read-only');
    for (const key of ['OPENAI_API_KEY', 'CODEX_API_KEY', 'OPENAI_BASE_URL']) {
        assert.equal(process.env[key], undefined, key);
    }

    const path = process.env.STUB_VERIFIER_PATH;
    const scenario = process.env.STUB_VERIFIER_SCENARIO;
    const prompt = readFileSync(0, 'utf8');
    const fixtureConfig = config.filter(value => value.startsWith('mcp_servers.'));
    const read = {
        type: 'mcp_tool_call',
        server: 'fixture',
        tool: 'read_opening_balance',
        arguments: { scenario },
        status: 'completed'
    };
    if (path === 'direct') {
        assert.deepEqual(fixtureConfig, []);
        const figures = JSON.parse(prompt.trim().split('\n').at(-1));
        assert.equal(figures.observedBalance, scenario === 'missing-observation' ? null : 100000);
    } else {
        assert.ok(fixtureConfig.includes('mcp_servers.fixture.enabled_tools=["read_opening_balance"]'));
        assert.ok(prompt.startsWith(`Read scenario ${scenario} once with the fixture server's read_opening_balance tool.`), prompt);
    }

    const usage = { input_tokens: 42, output_tokens: 7 };
    const events = [{ type: 'turn.completed', usage }];
    if (path === 'mcp' || process.env.STUB_VERIFIER_ACTION === 'extra-read') {
        events.unshift({ type: 'item.completed', item: read });
    }
    if (process.env.STUB_VERIFIER_ACTION === 'write') {
        events.unshift({ type: 'item.completed', item: { ...read, tool: 'write_opening_balance' } });
    }
    if (process.env.STUB_VERIFIER_ACTION === 'command') {
        events.unshift({ type: 'item.completed', item: { type: 'command_execution' } });
    }
    writeFileSync(args[args.indexOf('-o') + 1], 'Stub answer');
    process.stdout.write(events.map(event => JSON.stringify(event)).join('\n') + '\n');
}

test('live verifier enforces subscription login and read-only actions with a stub CLI', t => {
    const directory = mkdtempSync(join(tmpdir(), 'financial-explanation-'));
    t.after(() => rmSync(directory, { recursive: true, force: true }));
    writeFileSync(join(directory, 'codex'), '#!/usr/bin/env node\n(' + stubCodex.toString() + ')();\n',
        { mode: 0o700 });

    function verify(path, scenario, action = 'none') {
        const result = spawnSync('python3', [verifier, '--scenario', scenario, '--path', path], {
            encoding: 'utf8',
            timeout: 5000,
            env: {
                PATH: [directory, dirname(process.execPath), process.env.PATH].join(delimiter),
                HOME: directory,
                CODEX_HOME: directory,
                OPENAI_API_KEY: 'stub-openai-key',
                CODEX_API_KEY: 'stub-codex-key',
                OPENAI_BASE_URL: 'https://example.invalid',
                STUB_VERIFIER_PATH: path,
                STUB_VERIFIER_SCENARIO: scenario,
                STUB_VERIFIER_ACTION: action
            }
        });
        assert.ifError(result.error);
        return result;
    }

    for (const scenario of ['complete', 'missing-observation']) {
        for (const path of ['direct', 'mcp']) {
            const result = verify(path, scenario);
            assert.equal(result.status, 0, `${path} / ${scenario}: ${result.stderr}`);
            assert.deepEqual(JSON.parse(result.stdout), {
                scenario,
                path,
                answer: 'Stub answer',
                completed_model_turns: 1,
                mcp_calls: path === 'mcp' ? 1 : 0,
                usage: { input_tokens: 42, output_tokens: 7 },
                underlying_model_request_count: null,
                price_per_call: null
            });
        }
    }

    for (const [path, action, error] of [
        ['direct', 'extra-read', /Unexpected fixture tool call count/],
        ['direct', 'command', /Unexpected model action: command_execution/],
        ['mcp', 'write', /The expected synthetic fixture read did not complete/]
    ]) {
        const result = verify(path, 'complete', action);
        assert.equal(result.status, 1, result.stderr);
        assert.match(result.stderr, error);
        assert.equal(result.stdout, '');
    }
});

for (const scenario of ['complete', 'missing-observation']) {
    test(`direct and MCP explanations use the same synthetic figures for ${scenario}`, async () => {
        const result = await compare(scenario);
        const missing = scenario === 'missing-observation';
        for (const path of [result.direct, result.mcp]) {
            assert.deepEqual(path.figures, {
                fixture: 'Issue #79 synthetic opening-balance example',
                currency: 'RUB',
                recordedNetMovement: -50000,
                observedBalance: missing ? null : 100000,
                subsequentExpense: 5000
            });
            assert.equal(path.explanation.openingBalance, missing ? null : 150000);
            assert.equal(path.explanation.balanceAfterExpense, missing ? null : 95000);
            assert.match(path.explanation.text, /Issue #79.*-50,000 RUB.*5,000 RUB/);
            if (missing) {
                assert.match(path.explanation.text, /observed balance is missing/);
                assert.match(path.explanation.text, /opening balance and balance after the expense are unknown/);
                assert.doesNotMatch(path.explanation.text, /100,000|150,000|95,000/);
            } else {
                assert.match(path.explanation.text, /100,000 RUB − \(-50,000 RUB\) = 150,000 RUB/);
                assert.match(path.explanation.text, /100,000 RUB − 5,000 RUB = 95,000 RUB/);
            }
            assert.equal(path.reads, 1);
            assert.equal(path.modelCalls, 0);
        }
        assert.deepEqual(result.direct.explanation, result.mcp.explanation);
        assert.equal(result.measurement, 'offline');
        assert.equal(result.direct.toolCalls, 0);
        assert.equal(result.mcp.toolCalls, 1);
        assert.equal(result.modelUsage, 'unavailable');
        assert.equal(result.subscriptionPricePerCall, 'unavailable');
    });
}

test('MCP rejects requests outside the synthetic scenarios', async () => {
    await assert.rejects(readViaMcp('private-account'), /Expected the synthetic read tool and a scenario/);
});

test('MCP discovers only the synthetic read tool and rejects an unlisted write', async () => {
    const { toolCalls } = await withMcpSession(async request => {
        const { tools } = await request('tools/list');
        assert.deepEqual(tools.map(({ name }) => name), ['read_opening_balance']);
        assert.equal(tools[0].annotations.readOnlyHint, true);

        const args = { scenario: 'complete' };
        await assert.rejects(
            request('tools/call', { name: 'write_opening_balance', arguments: args }),
            /Expected the synthetic read tool and a scenario/
        );
        const read = await request('tools/call', { name: 'read_opening_balance', arguments: args });
        assert.equal(read._meta['finance-lab/fixtureReads'], 1);
    });
    assert.equal(toolCalls, 2);
});
