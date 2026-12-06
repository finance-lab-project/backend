const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const root = path.resolve(__dirname, '../../..');
const handbook = path.resolve(root, process.env.DOCS_CHECKOUT || 'target-dependencies/docs');
const read = file => readFileSync(path.join(file.startsWith('docs/') ? handbook : root, file), 'utf8');

test('the contributor section links to the fixture, MIT license, security contact and source notes', () => {
    const section = read('README.md').split('## Contributing\n')[1]?.split('\n## ')[0];
    assert.ok(section, 'README has a Contributing section');
    for (const file of [
        'docs/budget-pilot-guide.md#run-the-local-fixture',
        'LICENSE',
        'SECURITY.md',
        'docs/moex-instrument-source.md',
        'docs/sber-retail-savings-source.md',
    ]) {
        const url = file.startsWith('docs/') ? 'https://github.com/finance-lab-project/docs/blob/main/' + file : file;
        assert.ok(section.includes(`](${url})`), `Missing contributor link to ${file}`);
        const [name, anchor] = file.split('#');
        const contents = read(name);
        if (anchor) {
            assert.ok(contents.split('\n').some(line =>
                line.startsWith('## ') && line.slice(3).toLowerCase().replaceAll(' ', '-') === anchor));
        }
    }
    assert.match(read('LICENSE'), /^MIT License\r?\n/);
    assert.match(read('SECURITY.md'), /\/security\/advisories\/new\)/);
    assert.match(section, /\/actions\/workflows\/verify\.yml\)/);
});

test('the documented source run uses the JDK and JAR from the Maven POM', () => {
    const pom = read('pom.xml');
    const [, artifact, version] = pom.match(/<artifactId>(finance-lab)<\/artifactId>\s*<version>([^<]+)<\/version>/);
    const [, javaVersion] = pom.match(/<java.version>([^<]+)<\/java.version>/);
    const section = read('docs/budget-pilot-guide.md').split('## Run the local fixture\n')[1];

    assert.ok(section.includes(`JDK ${javaVersion}`));
    assert.match(section, /^mvn verify\b/m);
    assert.ok(section.includes(`-jar target/${artifact}-${version}.jar --spring.profiles.active=fixture`));
    assert.match(section, /^export BUDGET_DB="\$fixture_dir\/fixture\.sqlite"$/m);
});
